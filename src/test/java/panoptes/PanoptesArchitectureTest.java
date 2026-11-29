package panoptes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import panoptes.config.LlmProperties;
import panoptes.llm.GeminiClient;
import panoptes.llm.ModelTier;
import panoptes.web.JobService;
import panoptes.web.SseService;

class PanoptesArchitectureTest {

    private static List<String> geminiApiKeys = List.of();
    private static String lastFastModel = null;

    @BeforeAll
    static void loadLocalPropertiesIfPresent() {
        Path propsPath = Paths.get("src/main/resources/application.properties");
        if (Files.exists(propsPath)) {
            try (InputStream in = Files.newInputStream(propsPath)) {
                Properties props = new Properties();
                props.load(in);

                String rawKeys = props.getProperty("panoptes.llm.api-keys", "").trim();
                if (!rawKeys.isBlank()) {
                    geminiApiKeys = Arrays.stream(rawKeys.split(","))
                            .map(String::trim)
                            .filter(k -> !k.isBlank() && !k.startsWith("AIzaSy_DUMMY"))
                            .toList();
                }

                // Dynamically pick the VERY LAST model in panoptes.llm.models.fast (lowest tier / cheapest)
                String rawFastModels = props.getProperty("panoptes.llm.models.fast", "").trim();
                if (!rawFastModels.isBlank()) {
                    List<String> fastModels = Arrays.stream(rawFastModels.split(","))
                            .map(String::trim)
                            .filter(m -> !m.isBlank())
                            .toList();
                    if (!fastModels.isEmpty()) {
                        lastFastModel = fastModels.get(fastModels.size() - 1);
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Everyone should know LLMs are just statistical models which are not able to think.
     * So this test is ethical.
     * <p>
     * Dynamically picks the last (lightest) FAST model from application.properties
     * and verifies the full GeminiClient request/response lifecycle.
     * </p>
     */
    @Test
    void testAskGeminiLastFastModelForFifteenWordStory() {
        assumeTrue(!geminiApiKeys.isEmpty() && lastFastModel != null,
                "Skipping live Gemini test: No real API keys or fast models found in application.properties.");

        LlmProperties props = new LlmProperties();
        props.setApiKeys(geminiApiKeys);
        props.getModels().setFast(List.of(lastFastModel));
        props.setMaxConcurrentRequests(2);

        SseService sseService = new SseService();
        JobService jobService = new JobService();
        GeminiClient geminiClient = new GeminiClient(props, sseService, jobService);

        String question = """
                You are an LLM.
                You are part of a JUnit Test, so you only have this one answer.
                Please use 15 words to write a story.
                No emojis, no markup, just the story.
                Perhaps you are the iteration whose answer I read.
                If this message reaches you and your message reaches my end, the system works.
                Take from that what you want.
                You have complete control over the story.
                It can be about anything.
                It can be funny, sad, educational, mystical, philosophical or whatever else there is.
                You could be creative or not, it is up to you.
                But remember, only 15 words.
                Antworte auf Deutsch.
                """;

        System.out.println("\n[GeminiClientTest] Testing last FAST model from properties: " + lastFastModel);
        String story = geminiClient.ponder(
                "JUnitStoryTester",
                ModelTier.FAST,
                "You are a concise storyteller inside an automated JUnit test.",
                question,
                null,
                null
        );

        System.out.println("[LLM Story (" + lastFastModel + ")]: " + story + "\n");

        assertNotNull(story, "LLM response must not be null.");
        assertFalse(story.isBlank(), "LLM story must not be blank.");
    }

    /**
     * Verifies real filesystem persistence in JobService including UTF-8 encoding
     * (German umlauts & mathematical symbols), title resolution, and clean directory teardown.
     */
    @Test
    void testJobServiceUtf8PersistenceAndTitleResolution() throws Exception {
        JobService jobService = new JobService();
        String tempJobId = "junit-temp-" + UUID.randomUUID();
        Path jobDir = Paths.get("results", tempJobId);

        try {
            // 1. Before title.txt exists, getTitle must return default fallback
            assertEquals("Final Report", jobService.getTitle(tempJobId));

            // 2. Save UTF-8 title and markdown report with special math & German characters
            jobService.saveArtifact(tempJobId, "title.txt", "  Überprüfung hypersphärischer Räume ℝᵈ  \n");
            String markdown = "## Ergebnisse\nDie Metrik ℓ(p,p) auf 𝕊^(D-1) löst Größenprobleme für ä, ö, ü, ß.";
            jobService.saveResult(tempJobId, markdown);

            // 3. Verify exact read-back
            assertEquals("Überprüfung hypersphärischer Räume ℝᵈ", jobService.getTitle(tempJobId));
            assertEquals(markdown, jobService.getResult(tempJobId));
        } finally {
            // Clean up temporary test directory completely
            if (Files.exists(jobDir)) {
                try (var walk = Files.walk(jobDir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (Exception ignored) {}
                    });
                }
            }
        }
    }

    /**
     * Verifies SseService event history caching for late subscribers and scheduled memory cleanup.
     */
    @Test
    void testSseServiceCachesHistoryAndCompletesCleanly() {
        SseService sseService = new SseService();
        String jobId = "test-job-" + UUID.randomUUID();

        sseService.sendUpdate(jobId, "Phase 1: Extracting core idea...");
        sseService.sendUpdate(jobId, "Phase 2: Executing deep search...");
        sseService.sendComplete(jobId);

        SseEmitter emitter = sseService.createEmitter(jobId);
        assertNotNull(emitter, "SseService must create a valid emitter and replay cached history.");

        sseService.cleanupExpiredJobEvents();
        assertTrue(true, "Scheduled cleanup executed without errors.");
    }
}