package panoptes.service.orchestrator;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import panoptes.agent.CitationQaAgent;
import panoptes.agent.LogicalFallacyQaAgent;
import panoptes.agent.QaCorrectionPlannerAgent;
import panoptes.agent.RevisionAgent;
import panoptes.dto.PlanStep;
import panoptes.dto.ResearchContext;
import panoptes.dto.ValidatedResult;
import panoptes.util.CitationUtil;
import panoptes.web.JobService;
import panoptes.web.SseService;

/**
 * The orchestration layer dedicated to Quality Assurance (QA) and hallucination prevention.
 * <p>
 * This service enforces Panoptes' strict epistemic standards by deploying a "Panel of Auditors"
 * and managing an autonomous, iterative feedback and corrective research loop:
 * <ol>
 *   <li><b>Hard Java Check:</b> Verifies if the referenced ID actually exists in the local paper database. If it is fabricated, the claim instantly fails.</li>
 *   <li><b>Citation Fidelity:</b> Dispatches sources to the {@link panoptes.agent.CitationQaAgent} to ensure the drafted claim matches the original abstract without cherry-picking or concept shifting.</li>
 *   <li><b>Logical & Scale Audit:</b> Dispatches sources to the {@link panoptes.agent.LogicalFallacyQaAgent} to detect false equivalences, mismatched physical units, and scale conflations (e.g., cosmological FLRW metrics vs. local black hole interiors).</li>
 * </ol>
 * </p>
 * <p>
 * If a section fails the QA process, the orchestrator does not simply soften or delete the claims.
 * Instead, it triggers an autonomous corrective loop to actively resolve the issue:
 * <ul>
 *   <li>It invokes the {@link panoptes.agent.QaCorrectionPlannerAgent} to analyze the failed draft alongside the exact auditor feedback and generate targeted search queries.</li>
 *   <li>It dispatches these queries to the {@link panoptes.service.orchestrator.InvestigationOrchestrator} to execute standard searches and retrieve new empirical facts.</li>
 *   <li>It utilizes the {@link panoptes.agent.RevisionAgent} to rewrite the section, replacing hallucinated or weak claims with the newly retrieved, verified citations.</li>
 * </ul>
 * This corrective loop is repeated up to a configured threshold to ensure rigorous fact-checking and maximum report integrity.
 * </p>
 */
@Service
public class QaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(QaOrchestrator.class);
    
    // Robuste Regex, die alle <cite>-Varianten sicher erkennt
    private static final Pattern CITE_ID_PATTERN = Pattern.compile(
            "`?\\\\?<cite\\b[^>]*id=[\"']([^\"']+)[\"'][^>]*>", 
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private final CitationQaAgent citationQaAgent;
    private final LogicalFallacyQaAgent logicQaAgent;
    private final RevisionAgent revisionAgent;
    private final QaCorrectionPlannerAgent qaCorrectionPlanner;
    private final InvestigationOrchestrator investigationOrchestrator;
    private final JobService jobService;
    private final SseService sseService;

    public QaOrchestrator(CitationQaAgent citationQaAgent, LogicalFallacyQaAgent logicQaAgent, 
                          RevisionAgent revisionAgent, QaCorrectionPlannerAgent qaCorrectionPlanner,
                          @Lazy InvestigationOrchestrator investigationOrchestrator,
                          JobService jobService, SseService sseService) {
        this.citationQaAgent = citationQaAgent;
        this.logicQaAgent = logicQaAgent;
        this.revisionAgent = revisionAgent;
        this.qaCorrectionPlanner = qaCorrectionPlanner;
        this.investigationOrchestrator = investigationOrchestrator;
        this.jobService = jobService;
        this.sseService = sseService;
    }

    public String performSectionQa(ResearchContext context, String sectionTitle, String sectionContent) {
        String safeTitle = sectionTitle.replaceAll("[^a-zA-Z0-9\\-_]", "_");
        String currentContent = sectionContent;
        int maxRetries = 3;
        boolean sectionPerfect = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            sseService.sendUpdate(context.getJobId(), "QA Panel (Attempt " + attempt + "/" + maxRetries + "): Verifying citations & logic for " + sectionTitle + "...");
            QaEvaluationResult result = evaluateContent(context, currentContent);
            
            if (!result.failed()) {
                jobService.saveArtifact(context.getJobId(), "QA/PASSED_" + safeTitle + "_Att" + attempt + ".txt", "Section: " + sectionTitle + "\n\n" + result.feedback());
                currentContent = result.cleanedContent();
                sectionPerfect = true;
                break; 
            } else {
                jobService.saveArtifact(context.getJobId(), "QA/FAILED_" + safeTitle + "_Att" + attempt + ".txt", "Section: " + sectionTitle + "\n\n" + result.feedback());
                log.warn("Section QA failed for {} on attempt {}:\n{}", sectionTitle, attempt, result.feedback());
                
                if (attempt == maxRetries) {
                    sseService.sendUpdate(context.getJobId(), "Max QA attempts reached. Forcing Editor to ruthlessly fix or delete invalid claims...");
                    currentContent = revisionAgent.rewriteWithFacts(result.cleanedContent(), result.feedback(), List.of(), context.getLanguage());
                } else {
                    sseService.sendUpdate(context.getJobId(), "QA Failed! Triggering corrective verification research & abstract check...");
                    List<PlanStep> correctiveSteps = qaCorrectionPlanner.planCorrection(currentContent, result.feedback(), context.getLanguage());
                    List<String> newFacts = investigationOrchestrator.executeStandardSearch(context, correctiveSteps);
                    
                    sseService.sendUpdate(context.getJobId(), "QA Research complete. Rewriting section with original abstracts & new empirical facts...");
                    currentContent = revisionAgent.rewriteWithFacts(result.cleanedContent(), result.feedback(), newFacts, context.getLanguage());
                }
            }
        }

        if (!sectionPerfect) {
            sseService.sendUpdate(context.getJobId(), "Finalizing section '" + sectionTitle + "' after forced correction.");
            QaEvaluationResult finalResult = evaluateContent(context, currentContent);
            jobService.saveArtifact(context.getJobId(), "QA/FINAL_FORCED_FIX_" + safeTitle + ".txt", "Section: " + sectionTitle + "\n\n" + finalResult.feedback());
        }

        return CitationUtil.enrichCiteTags(currentContent, context.getPaperDatabase());
    }

    public String performGlobalRedTeamQa(ResearchContext context, String assembledDraft) {
        String currentDraft = assembledDraft;
        int maxRetries = 3;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            sseService.sendUpdate(context.getJobId(), "Final QA Pass (Attempt " + attempt + "/" + maxRetries + "): Verifying edited Red Team citations...");
            
            String[] sections = currentDraft.split("(?m)(?=^## )");
            StringBuilder repairedReport = new StringBuilder();
            StringBuilder globalLog = new StringBuilder();
            boolean anySectionFailed = false;

            for (String sectionText : sections) {
                if (sectionText.trim().isBlank()) continue;
                
                String header = "";
                String body = sectionText;
                if (sectionText.startsWith("## ")) {
                    int firstNewline = sectionText.indexOf('\n');
                    if (firstNewline != -1) {
                        header = sectionText.substring(0, firstNewline);
                        body = sectionText.substring(firstNewline).trim();
                    }
                }
                
                QaEvaluationResult result = evaluateContent(context, body);
                globalLog.append("--- SECTION FEEDBACK ---\n")
                         .append(result.feedback().isBlank() ? "No citations in this section.\n\n" : result.feedback() + "\n\n");

                String finalContent = result.cleanedContent();
                
                if (result.failed()) {
                    anySectionFailed = true;
                    sseService.sendUpdate(context.getJobId(), "Global QA found errors. Triggering corrective research...");
                    
                    List<PlanStep> correctiveSteps = qaCorrectionPlanner.planCorrection(finalContent, result.feedback(), context.getLanguage());
                    List<String> newFacts = investigationOrchestrator.executeStandardSearch(context, correctiveSteps);
                    
                    finalContent = revisionAgent.rewriteWithFacts(finalContent, result.feedback(), newFacts, context.getLanguage());
                }
                
                if (!header.isBlank()) {
                    repairedReport.append(header).append("\n\n");
                }
                repairedReport.append(finalContent).append("\n\n");
            }

            currentDraft = repairedReport.toString().trim();

            if (!anySectionFailed) {
                jobService.saveArtifact(context.getJobId(), "QA/PASSED_GLOBAL_RedTeam_Att" + attempt + ".txt", globalLog.toString());
                break;
            } else {
                jobService.saveArtifact(context.getJobId(), "QA/FAILED_GLOBAL_RedTeam_Att" + attempt + ".txt", globalLog.toString());
            }
        }
        
        return CitationUtil.enrichCiteTags(currentDraft, context.getPaperDatabase());
    }
    
    private QaEvaluationResult evaluateContent(ResearchContext context, String content) {
        Matcher m = CITE_ID_PATTERN.matcher(content);
        List<String> usedIds = new ArrayList<>();
        StringBuffer sb = new StringBuffer();
        
        while (m.find()) {
            String fullTag = m.group();
            String rawId = m.group(1);
            String cleanId = rawId.replace("–", "-").replace("—", "-").trim();
            usedIds.add(cleanId);
            
            // Nur innerhalb des <cite>-Tags ersetzen, niemals blind im gesamten Fließtext!
            if (!rawId.equals(cleanId)) {
                String fixedTag = fullTag.replace(rawId, cleanId);
                m.appendReplacement(sb, Matcher.quoteReplacement(fixedTag));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(fullTag));
            }
        }
        m.appendTail(sb);
        String cleanedContent = sb.toString();

        List<ValidatedResult> sectionSources = new ArrayList<>();
        boolean failed = false;
        StringBuilder feedback = new StringBuilder();
        Set<String> failedIdsForAbstractInjection = new LinkedHashSet<>();

        for (String id : usedIds.stream().distinct().toList()) {
            ValidatedResult vr = context.getPaperDatabase().get(id);
            if (vr != null) {
                sectionSources.add(vr); 
            } else {
                failed = true;
                feedback.append("- ID [").append(id).append("] -> Valid: FALSE\n")
                        .append("  Reason: CRITICAL ERROR! This ID is hallucinated and does not exist in the database. You MUST completely remove the claim and the citation associated with it, or replace it with a verified new fact.\n\n");
            }
        }

        int batchSize = 30;
        for (int j = 0; j < sectionSources.size(); j += batchSize) {
            List<ValidatedResult> batch = sectionSources.subList(j, Math.min(j + batchSize, sectionSources.size()));
            String jobId = context.getJobId();
            
            // Parallel execution of CitationAuditor and LogicAuditor
            CompletableFuture<Map<String, CitationQaAgent.QaEvaluation>> citeFuture = CompletableFuture.supplyAsync(() -> {
                MDC.put("jobId", jobId);
                try {
                    return citationQaAgent.verifyCitations(cleanedContent, batch, context.getInternalLanguage());
                } finally {
                    MDC.remove("jobId");
                }
            });

            CompletableFuture<Map<String, LogicalFallacyQaAgent.QaEvaluation>> logicFuture = CompletableFuture.supplyAsync(() -> {
                MDC.put("jobId", jobId);
                try {
                    return logicQaAgent.verifyLogic(cleanedContent, batch, context.getInternalLanguage());
                } finally {
                    MDC.remove("jobId");
                }
            });

            Map<String, CitationQaAgent.QaEvaluation> citeEvals = citeFuture.join();
            Map<String, LogicalFallacyQaAgent.QaEvaluation> logicEvals = logicFuture.join();
            
            for (ValidatedResult vr : batch) {
                String paperId = vr.originalResult().id();
                var citeEval = citeEvals.get(paperId);
                var logicEval = logicEvals.get(paperId);
                
                boolean isCiteValid = citeEval != null && citeEval.valid();
                boolean isLogicValid = logicEval != null && logicEval.valid();
                
                if (!isCiteValid || !isLogicValid) {
                    failed = true;
                    failedIdsForAbstractInjection.add(paperId);
                    feedback.append("- ID [").append(paperId).append("] -> Valid: FALSE\n");
                } else {
                    feedback.append("- ID [").append(paperId).append("] -> Valid: TRUE\n");
                }
                
                feedback.append("  Citation Feedback: ").append(citeEval != null ? citeEval.reason() : "[No feedback received]").append("\n");
                feedback.append("  Logical Feedback: ").append(logicEval != null ? logicEval.reason() : "[No feedback received]").append("\n\n");
            }
        }

        // BREAKTHROUGH 2: Dedupliziert die Original-Abstracts aller fehlgeschlagenen Paper anhängen,
        // damit RevisionAgent und QaCorrectionPlanner den echten Wortlaut des Papers kennen!
        if (!failedIdsForAbstractInjection.isEmpty()) {
            feedback.append("\n--- ORIGINAL ABSTRACTS OF FLAGGED PAPERS (FOR ACCURATE CORRECTION) ---\n");
            for (String failedId : failedIdsForAbstractInjection) {
                ValidatedResult vr = context.getPaperDatabase().get(failedId);
                if (vr != null && vr.originalResult() != null) {
                    feedback.append("Paper ID [").append(failedId).append("]\n")
                            .append("Title: ").append(vr.originalResult().title()).append("\n")
                            .append("Peer-Reviewed: ").append(vr.isPeerReviewed() ? "YES" : "NO (Preprint)").append(" | Citations: ").append(vr.citationCount()).append("\n")
                            .append("Original Abstract: ").append(vr.originalResult().summary()).append("\n\n");
                }
            }
        }
        
        return new QaEvaluationResult(failed, feedback.toString().trim(), cleanedContent);
    }
    
    private record QaEvaluationResult(boolean failed, String feedback, String cleanedContent) {}
}