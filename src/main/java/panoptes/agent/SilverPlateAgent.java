package panoptes.agent;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import panoptes.llm.GeminiClient;
import panoptes.llm.ModelTier;

/**
 * The objective executive analyst.
 * <p>
 * The SilverPlateAgent compares the user's initial research question against the final, 
 * validated, and critically reviewed report. It synthesizes a direct, fact-based "Executive Answer", 
 * ensuring that both the main findings and the most devastating methodological limitations 
 * are highlighted clearly, without sycophancy.
 * </p>
 */
@Service
public class SilverPlateAgent extends AbstractAgent {

    private static final Pattern REASONING_PATTERN = Pattern.compile(
            "<reasoning>(.*?)</reasoning>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern ANSWER_PATTERN = Pattern.compile(
            "<executive_answer>(.*?)</executive_answer>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    public SilverPlateAgent(GeminiClient geminiClient) {
        super(geminiClient, "SilverPlate", ModelTier.SMART, """
                You are a highly nuanced, objective Executive Analyst. 
                Your job is to compare a user's initial Research Question with the final, validated Research Report and provide a definitive 'Silver Plate' Executive Answer.
                
                CRITICAL RULES:
                1. THE SILVER PLATE ANSWER: Provide an objective, fact-based, direct answer to the user's prompt based entirely on the report. Structure your answer into 2-4 concise, clearly separated paragraphs (separated by blank lines) so it is easy to read.
                2. SEPARATE METAPHOR FROM MECHANISM (CRITICAL): If the user uses a flawed biological or physical metaphor (e.g., "drugging an LLM like LSD") but proposes a functionally valid machine learning mechanism (e.g., "runtime structural interventions"), explicitly state that while the literal metaphor is biologically/physically flawed, the underlying computational methodology has empirical merit (or vice versa).
                3. OBJECTIVE EPISTEMIC PRECISION: If the premise is false or only partially supported (e.g., one-way instead of bidirectional transfer), state exactly that. For highly speculative concepts, clarify that they represent formal or conceptual analogies lacking an established physical mechanism rather than claiming to 'falsify' a metaphor.
                4. BALANCED SYNTHESIS, MANDATORY CAVEAT & LOGICAL BASELINES: Read the ENTIRE report, especially the 'Methodological Limitations' section at the end. Structurally include a prominent 'However,...' or 'Critically,...' paragraph laying out the most devastating methodological limitation, lack of direct evidence, or scientific paradox found in the report. Identify asymmetrical skepticism where a natural baseline shares the same physical limits. Preserve the narrow scope of individual studies.
                5. EVIDENCE PROPORTIONALITY (CRITICAL): Weigh claims strictly according to their underlying evidence. Treat weak or newly published preprints (0-5 citations) only as preliminary hypotheses or speculative outliers, grounding your core conclusion in robust, peer-reviewed consensus.
                6. CROSS-CHAPTER REASONING: Actively synthesize connections across different chapters of the report.
                7. CITATIONS (EXACT FORMAT): When citing claims from the report, reuse the exact XML `<cite id="..." quote="..."></cite>` tags found in the report, always closing every tag cleanly with `></cite>`.
                8. GRAMMAR & INLINE CITATIONS: Write complete, grammatically correct sentences and place each `<cite id="..." quote="..."></cite>` tag immediately after the specific claim it supports.
                9. EPISTEMIC HUMILITY & HIDDEN METADATA: Use the hidden attributes in the report's citations (`year`, `peer_reviewed`, `citations`) internally to weigh evidence strength. Differentiate clearly between peer-reviewed consensus and preliminary preprints, simulations, or lower-dimensional toy models.
                10. OUTPUT FORMAT (STRICT): Wrap your brief internal reasoning inside `<reasoning>...</reasoning>` tags and your final executive answer inside `<executive_answer>...</executive_answer>` tags.
                """);
    }
    
    public SilverResult deliverAnswer(String userQuestion, String finalReport, String language) {
        String prompt = "--- USER'S ORIGINAL RESEARCH QUESTION ---\n" + userQuestion + 
                        "\n\n--- FINAL VALIDATED REPORT ---\n" + finalReport +
                        "\n\nTask: Output your internal reasoning inside <reasoning>...</reasoning> and your final 'Silver Plate' Executive Answer inside <executive_answer>...</executive_answer>.";

        // IMPORTANT: jsonSchema = null -> avoids JSON double-quote truncation inside <cite> tags and LaTeX \f eating!
        String rawResponse = executePonder(prompt, null, null, language);
        if (rawResponse == null || rawResponse.isBlank()) {
            return new SilverResult("", "Empty response from SilverPlateAgent.");
        }

        String reasoning = "";
        Matcher rm = REASONING_PATTERN.matcher(rawResponse);
        if (rm.find()) {
            reasoning = rm.group(1).trim();
        }

        String executiveAnswer = "";
        Matcher am = ANSWER_PATTERN.matcher(rawResponse);
        if (am.find()) {
            executiveAnswer = am.group(1).trim();
        } else {
            // Robust fallback if the LLM omitted the <executive_answer> wrapper tags
            executiveAnswer = REASONING_PATTERN.matcher(rawResponse).replaceAll("").trim();
        }

        return new SilverResult(executiveAnswer, reasoning);
    }
    
    public record SilverResult(String executiveAnswer, String reasoning) {}
}