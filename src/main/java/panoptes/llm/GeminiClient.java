package panoptes.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.Part;
import com.google.genai.types.Schema;
import com.google.genai.types.HttpOptions;

import panoptes.config.LlmProperties;
import panoptes.web.JobService;
import panoptes.web.SseService;


/**
 * The core communication layer bridging the Panoptes agents with the Google Gemini API.
 * <p>
 * This client is designed for high-concurrency, fault-tolerant LLM interactions. It abstracts away 
 * the complexities of network requests and provides robust failure handling, including:
 * <ul>
 *   <li><b>Key Rotation:</b> Distributes requests across multiple API keys to prevent quota exhaustion.</li>
 *   <li><b>Resilience:</b> Implements exponential backoff for rate limits (429) and server overloads (503).</li>
 *   <li><b>Timeout Management:</b> Uses Virtual Threads to enforce strict API timeouts, preventing the 
 *       pipeline from hanging indefinitely on dead connections.</li>
 *   <li><b>Structured Output:</b> Enforces strict JSON schemas when requested by the agents.</li>
 * </ul>
 * </p>
 */
@Service
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    private final LlmProperties properties;
    private final SseService sseService; 
    private final JobService jobService;
    private final Semaphore concurrencyLimiter;
    
    private final AtomicInteger keyCounter = new AtomicInteger(0);
    private final ExecutorService timeoutExecutor = Executors.newVirtualThreadPerTaskExecutor();
    
    // Job statistics
    private final Map<String, AtomicInteger> jobErrorCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> jobCallCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> jobRetryCounts = new ConcurrentHashMap<>();

    // Smart Health & Cooldown Tracking (Shared across all Virtual Threads!)
    // 1. Global Model Cooldown: modelName -> timestamp until when it is overloaded (503 / Resource Busy)
    private final Map<String, Long> modelCooldownUntil = new ConcurrentHashMap<>();
    // 2. Per-Key + Per-Model Rate Limit Cooldown: "keyIndex:modelName" -> timestamp (429 Quota)
    private final Map<String, Long> keyModelCooldownUntil = new ConcurrentHashMap<>();
    // 3. Permanently invalid API keys (400 Invalid Key)
    private final Set<String> deadKeys = ConcurrentHashMap.newKeySet();
    
    public GeminiClient(LlmProperties properties, SseService sseService, JobService jobService) {
        this.properties = properties;
        this.sseService = sseService;
        this.jobService = jobService;
        int maxConcurrent = Math.max(1, properties.getMaxConcurrentRequests());
        this.concurrencyLimiter = new Semaphore(maxConcurrent, true);
    }

    /**
     * Backwards-compatible overload defaulting to ModelTier.SMART.
     */
    public String ponder(String agentName, String systemInstruction, String userPrompt, List<Part> files, Schema jsonSchema) {
        return ponder(agentName, ModelTier.SMART, systemInstruction, userPrompt, files, jsonSchema);
    }

    public String ponder(String agentName, ModelTier tier, String systemInstruction, String userPrompt, List<Part> files, Schema jsonSchema) {
        List<String> allKeys = properties.getApiKeys();
        List<String> tierModels = properties.getModelsForTier(tier);

        if (allKeys == null || allKeys.isEmpty()) {
            throw new IllegalStateException("No Gemini API keys configured in application.properties!");
        }
        if (tierModels == null || tierModels.isEmpty()) {
            throw new IllegalStateException("No Gemini models configured for tier: " + tier);
        }

        String callerAgent = StackWalker.getInstance().walk(frames -> frames
                .map(StackWalker.StackFrame::getClassName)
                .filter(className -> !className.contains("GeminiClient") && !className.contains("AbstractAgent"))
                .findFirst()
                .map(className -> className.substring(className.lastIndexOf('.') + 1))
                .orElse("UnknownCaller"));

        log.debug("LLM REQUEST FROM: {} [Tier: {}]", callerAgent, tier);
        String jobId = MDC.get("jobId");
        
        long callTimestamp = System.currentTimeMillis();
        String callId = UUID.randomUUID().toString().substring(0, 6);
        String filePrefix = callTimestamp + "_" + callId;
        
        if (jobId != null) {
            jobCallCounts.computeIfAbsent(jobId, k -> new AtomicInteger(0)).incrementAndGet();
            
            String promptDump = "--- TIER: " + tier + " ---\n--- SYSTEM ---\n" + systemInstruction + "\n\n--- USER ---\n" + userPrompt;
            if (files != null && !files.isEmpty()) {
                promptDump += "\n\n--- ATTACHED FILES ---\n[ " + files.size() + " binary files attached ]";
            }
            jobService.saveArtifact(jobId, "agents/" + agentName + "/" + filePrefix + "_prompt.txt", promptDump);
        }

        int attempt = 0;

        // Infinite resilience loop: Will not abort the research pipeline due to temporary 429/503 spikes!
        while (!Thread.currentThread().isInterrupted()) {
            attempt++;

            // Select the best available (Model, Key) pair that is NOT currently on cooldown
            Selection selection = selectBestModelAndKey(tierModels, allKeys);

            // If all models/keys in this tier are currently on cooldown, wait intelligently before firing
            if (selection.waitTimeMs() > 0) {
                long sleepMs = Math.min(selection.waitTimeMs(), 30_000L) + ThreadLocalRandom.current().nextLong(250, 1200);
                log.info("[{} | {}] All models/keys busy or on cooldown. Waiting {} ms for cooldown to expire...", agentName, tier, sleepMs);
                sleepOrThrow(sleepMs);
                continue;
            }

            String currentModel = selection.model();
            String currentKey = selection.key();

            try {
                // Limit parallel calls to avoid instant Free-Tier burst rate-limits
                concurrencyLimiter.acquire();
                String text;
                try (Client client = Client.builder()
                        .apiKey(currentKey)
                        .httpOptions(HttpOptions.builder().apiVersion("v1beta").build())
                        .build()) {
                    List<Part> parts = new ArrayList<>();
                    if (userPrompt != null && !userPrompt.isBlank()) {
                        parts.add(Part.fromText(userPrompt));
                    }
                    if (files != null) {
                        parts.addAll(files);
                    }

                    Content content = Content.fromParts(parts.toArray(Part[]::new));

                    GenerateContentConfig.Builder configBuilder = GenerateContentConfig.builder()
                            .systemInstruction(Content.fromParts(Part.fromText(systemInstruction)));

                    if (jsonSchema != null) {
                        configBuilder.responseMimeType("application/json")
                                     .responseSchema(jsonSchema);
                    }

                    CompletableFuture<String> llmCall = CompletableFuture.supplyAsync(() -> {
                        try {
                            GenerateContentResponse response = client.models.generateContent(
                                    currentModel, content, configBuilder.build()
                            );
                            return response.text();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, timeoutExecutor);

                    try {
                        text = llmCall.get(150, TimeUnit.SECONDS);
                    } catch (TimeoutException te) {
                        llmCall.cancel(true);
                        throw new RuntimeException("503 API HANG DETECTED (Timeout exceeded). Forcing retry...", te);
                    }
                } finally {
                    concurrencyLimiter.release();
                }

                if (jsonSchema != null && text != null) {
                    text = text.trim();
                    if (text.startsWith("```json")) text = text.substring(7);
                    else if (text.startsWith("```")) text = text.substring(3);
                    if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
                    text = text.trim();

                    text = text.replaceAll("(?<!\\\\)\\\\(frac|forall|beta|mathbb|mathbf|mathcal|binom|big|tau|theta|text|times|to|tilde|triangle|rho|rightarrow|nabla|neq|nu|notin)\\b", "\\\\\\\\$1");
                }

                if (jobId != null && text != null) {
                    String ext = (jsonSchema != null) ? ".json" : ".txt";
                    jobService.saveArtifact(jobId, "agents/" + agentName + "/" + filePrefix + "_response" + ext, text);
                    
                    int currentCalls = jobCallCounts.getOrDefault(jobId, new AtomicInteger(0)).get();
                    int currentRetries = jobRetryCounts.getOrDefault(jobId, new AtomicInteger(0)).get();
                    int currentErrors = jobErrorCounts.getOrDefault(jobId, new AtomicInteger(0)).get();
                    
                    String statsJson = String.format("{\n  \"total_llm_calls\": %d,\n  \"total_retries\": %d,\n  \"total_errors\": %d,\n  \"status\": \"IN_PROGRESS\"\n}", 
                            currentCalls, currentRetries, currentErrors);
                    jobService.saveArtifact(jobId, "execution_stats.json", statsJson);
                }
                
                // Success! Clear any lingering model cooldown if it just responded
                modelCooldownUntil.remove(currentModel);
                return text;

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Thread was interrupted during LLM call.", ie);
            } catch (Exception e) {
                String errorMsg = extractFullErrorMessage(e).toUpperCase();
                
                if (jobId != null) {
                    jobRetryCounts.computeIfAbsent(jobId, k -> new AtomicInteger(0)).incrementAndGet();
                    int fails = jobErrorCounts.computeIfAbsent(jobId, k -> new AtomicInteger(0)).incrementAndGet();
                    if (fails >= 5 && fails % 5 == 0) {
                        sseService.sendUpdate(jobId, "[API_DELAY_WARNING]:" + fails);
                    }
                }

                // CASE 1: DEAD API KEY (400 API_KEY_INVALID) -> Blacklist key permanently
                if (errorMsg.contains("API KEY NOT VALID") || errorMsg.contains("API_KEY_INVALID")) {
                    log.error("[DEAD KEY] Permanently removing invalid API key from rotation: {}", maskKey(currentKey));
                    deadKeys.add(currentKey);
                    if (deadKeys.size() >= allKeys.size()) {
                        throw new RuntimeException("All configured Gemini API keys are invalid!", e);
                    }
                    continue;
                }

				// CASE 1b: MODEL NOT FOUND OR INVALID REQUEST (400 / 404)
				if (errorMsg.contains("400") || errorMsg.contains("404") || errorMsg.contains("INVALID_ARGUMENT")
						|| errorMsg.contains("NOT_FOUND")) {
					// Put this specific model on cooldown so the next attempt tries a fallback
					// model (in case one model name in properties is invalid)
					modelCooldownUntil.put(currentModel, System.currentTimeMillis() + 60_000L);
					if (attempt >= tierModels.size()) {
						throw new RuntimeException(
								"Fatal 400/404 Invalid Argument or Model Not Found across all configured models in tier "
										+ tier + ": " + errorMsg,
								e);
					}
					log.warn(
							"[400/404 ERROR] Model '{}' rejected request (Attempt {}). Switching to next model in tier...",
							currentModel, attempt);
					continue;
				}

                // CASE 2: SERVER OVERLOAD / RESOURCE BUSY (503 / UNAVAILABLE / OVERLOADED / TIMEOUT)
                // This is a MODEL-level issue on Google's servers. Switching keys won't help; cooldown the MODEL!
                if (errorMsg.contains("503") || errorMsg.contains("UNAVAILABLE") || errorMsg.contains("OVERLOADED") 
                        || errorMsg.contains("RESOURCE BUSY") || errorMsg.contains("RESOURCE_BUSY")
                        || errorMsg.contains("TIMEOUT") || errorMsg.contains("DEADLINE_EXCEEDED")) {
                    
                    long cooldownMs = Math.min(15_000L * Math.max(1, attempt / tierModels.size()), 90_000L);
                    modelCooldownUntil.put(currentModel, System.currentTimeMillis() + cooldownMs);
                    log.warn("[503 MODEL BUSY] Model '{}' is overloaded (Attempt {}). Cooling down model globally for {}s and switching model...", 
                            currentModel, attempt, cooldownMs / 1000);
                    
                    sleepOrThrow(500L + ThreadLocalRandom.current().nextLong(500));
                    continue;
                }

                // CASE 3: RATE LIMIT / QUOTA (429 / RESOURCE_EXHAUSTED)
                // This is specific to this (API Key + Model) pair. Cooldown this pair and try the NEXT KEY on the same model!
                if (errorMsg.contains("429") || errorMsg.contains("RESOURCE_EXHAUSTED") || errorMsg.contains("QUOTA") || errorMsg.contains("RATE_LIMIT")) {
                    // Check if it's a daily quota vs per-minute quota
                    boolean isDailyQuota = errorMsg.contains("PER_DAY") || errorMsg.contains("DAY");
                    long cooldownMs = isDailyQuota ? 15 * 60_000L : 60_000L; // 15 min for daily, 60s for RPM/TPM
                    
                    String pairKey = pairId(currentKey, currentModel);
                    keyModelCooldownUntil.put(pairKey, System.currentTimeMillis() + cooldownMs);
                    log.warn("[429 QUOTA] Key {} hit rate limit on '{}' (Attempt {}). Cooling down this Key+Model pair for {}s and rotating key...", 
                            maskKey(currentKey), currentModel, attempt, cooldownMs / 1000);
                    
                    sleepOrThrow(300L + ThreadLocalRandom.current().nextLong(400));
                    continue;
                }

                // CASE 4: OTHER ERRORS (Network glitch, transient 500, etc.)
                long backoffMs = Math.min(2000L * attempt, 30_000L);
                log.warn("[API ERROR] Unexpected error with '{}' (Attempt {}): {}. Retrying in {} ms...", 
                        currentModel, attempt, errorMsg, backoffMs);
                sleepOrThrow(backoffMs);
            }
        }

        throw new RuntimeException("LLM ponder() aborted because thread was interrupted.");
    }

    /**
     * Picks the highest-priority model in the tier that is not globally overloaded (503),
     * and pairs it with the next round-robin API key that is not rate-limited (429) for that model.
     */
    private Selection selectBestModelAndKey(List<String> models, List<String> keys) {
        long now = System.currentTimeMillis();
        long shortestWaitMs = Long.MAX_VALUE;

        int startKeyIdx = keyCounter.getAndIncrement();

        // Try models in order of preference (first in properties = highest priority)
        for (String model : models) {
            long modelReadyAt = modelCooldownUntil.getOrDefault(model, 0L);
            if (now < modelReadyAt) {
                shortestWaitMs = Math.min(shortestWaitMs, modelReadyAt - now);
                continue; // Model is globally busy (503), check next model immediately!
            }

            // Model is healthy! Now find an available API key for this model (round-robin)
            for (int k = 0; k < keys.size(); k++) {
                String key = keys.get((startKeyIdx + k) % keys.size());
                if (deadKeys.contains(key)) {
                    continue;
                }

                long pairReadyAt = keyModelCooldownUntil.getOrDefault(pairId(key, model), 0L);
                if (now >= pairReadyAt) {
                    // Found a healthy model AND an available key!
                    return new Selection(model, key, 0L);
                } else {
                    shortestWaitMs = Math.min(shortestWaitMs, pairReadyAt - now);
                }
            }
        }

        // Everything is currently on cooldown! Return how long until the earliest one becomes free.
        long wait = (shortestWaitMs == Long.MAX_VALUE) ? 5000L : Math.max(500L, shortestWaitMs);
        return new Selection(null, null, wait);
    }

    private record Selection(String model, String key, long waitTimeMs) {}

    private String pairId(String key, String model) {
        return key + "::" + model;
    }

    private String maskKey(String key) {
        if (key == null || key.length() < 8) return "***";
        return "..." + key.substring(key.length() - 4);
    }

    private String extractFullErrorMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable curr = t;
        while (curr != null) {
            if (curr.getMessage() != null) {
                sb.append(curr.getMessage()).append(" | ");
            }
            curr = curr.getCause();
        }
        return sb.toString();
    }

    private void sleepOrThrow(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for Gemini API retry/cooldown", ie);
        }
    }
    
    public int getCallCount(String jobId) {
        return jobCallCounts.getOrDefault(jobId, new AtomicInteger(0)).get();
    }
    
    public int getRetryCount(String jobId) {
        return jobRetryCounts.getOrDefault(jobId, new AtomicInteger(0)).get();
    }
    
    public void cleanupStats(String jobId) {
        jobCallCounts.remove(jobId);
        jobRetryCounts.remove(jobId);
        jobErrorCounts.remove(jobId);
    }
}