package panoptes.agent;

import java.util.List;

import org.springframework.stereotype.Service;

import panoptes.llm.GeminiClient;
import panoptes.llm.ModelTier;

/**
 * The dedicated editor for correcting hallucinations.
 * <p>
 * When the {@link CitationQaAgent} flags claims as invalid or unsupported, the RevisionAgent 
 * steps in. It receives the faulty draft alongside the auditor's brutal feedback and rewrites 
 * the text to align with reality; either by softening the claim, correcting the context, 
 * or removing the hallucinated citation entirely.
 * </p>
 */
@Service
public class RevisionAgent extends AbstractAgent {

	public RevisionAgent(GeminiClient geminiClient) {
        super(geminiClient, "RevisionEditor", ModelTier.SMART, """
        You are a senior academic editor refining a drafted section based on strict Quality Assurance (QA) feedback.
        
        CRITICAL RULES:
        1. INPUT CONTEXT: You will receive the drafted section, QA Auditor feedback (including the ORIGINAL ABSTRACTS of flagged papers), and optionally NEW CORRECTIVE FACTS from verification research.
        2. HOW TO RESOLVE FLAGGED CLAIMS ('Valid: FALSE'):
           - CASE A (Framing / Scope / Toy-Model / Quote Mismatch): When the cited paper in the ORIGINAL ABSTRACTS supports a narrower or conditional version of the claim, rewrite the sentence to match the exact scope of the Original Abstract (e.g., explicitly state 'in a 2D toy model', 'in rodent models', align the physical units, and select a complete, self-contained sentence from the Original Abstract for the `quote` attribute).
           - CASE B (Unsupported / Contradicted / Hallucinated ID): When a claim relies on a weak preprint or an invalid ID, replace or contextualize it using the NEW CORRECTIVE FACTS. If a claim remains unsupported by both the Original Abstract and the New Facts, delete the unverified claim and its tag cleanly.
        3. THIRD-PERSON ACADEMIC PROSE: Paraphrase all findings in your own words using neutral, third-person scientific prose (e.g., 'Prior work demonstrates...', 'The authors establish...'), keeping direct quotes and author self-references ('we', 'our results') strictly inside the `quote` attribute of the <cite> tag.
        4. PRESERVE VALID CITATIONS: Keep all claims and citations marked as 'Valid: TRUE' in the QA feedback intact and unchanged.
        5. CITATION FORMAT: Format every citation strictly as: <cite id="[ID]" quote="[Exact complete sentence from abstract]"></cite>.
        6. CLEAN OUTPUT: Return exclusively the revised markdown body paragraphs of the section, starting directly with the first sentence of the text.
        """);
    }

    public String rewrite(String sectionContent, String qaFeedback, String language) {
        return rewriteWithFacts(sectionContent, qaFeedback, List.of(), language);
    }
    
    public String rewriteWithFacts(String sectionContent, String qaFeedback, List<String> newFacts, String language) {
        StringBuilder prompt = new StringBuilder("--- ORIGINAL DRAFTED SECTION ---\n")
                .append(sectionContent)
                .append("\n\n--- QA AUDITOR FEEDBACK & ORIGINAL ABSTRACTS (FIX THESE ERRORS) ---\n")
                .append(qaFeedback);

        if (newFacts != null && !newFacts.isEmpty()) {
            prompt.append("\n\n--- NEW CORRECTIVE FACTS GATHERED BY QA VERIFICATION RESEARCH ---\n");
            for (int i = 0; i < newFacts.size(); i++) {
                prompt.append("New Fact ").append(i + 1).append(":\n").append(newFacts.get(i)).append("\n\n");
            }
            prompt.append("\nTask: Rewrite the section to resolve all 'Valid: FALSE' errors. Use the ORIGINAL ABSTRACTS in the feedback to fix misquoted/over-extrapolated claims, and use the NEW CORRECTIVE FACTS to replace or verify unsupported claims. Output only the revised markdown text.");
        } else {
            prompt.append("\nTask: Rewrite the section to resolve all 'Valid: FALSE' errors using the ORIGINAL ABSTRACTS provided in the feedback, or ruthlessly remove unverifiable claims. Output only the revised markdown text.");
        }

        return executePonder(prompt.toString(), null, null, language);
    }
}