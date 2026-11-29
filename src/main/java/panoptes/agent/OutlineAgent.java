package panoptes.agent;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.Schema;
import com.google.genai.types.Type.Known;

import panoptes.llm.GeminiClient;
import panoptes.llm.ModelTier;

/**
 * The structural architect of the literature review.
 * <p>
 * The OutlineAgent takes the massive pool of coherent facts and organizes them into a logical, 
 * sequential blueprint for the final report. It defines section titles and provides strict, 
 * highly specific instructions for the writers on which facts belong in which section, 
 * ensuring proper domain segregation and narrative flow.
 * </p>
 */
@Service
public class OutlineAgent extends AbstractAgent {
    private final ObjectMapper mapper;

    public OutlineAgent(GeminiClient geminiClient, ObjectMapper mapper) {
        super(geminiClient, "Architect", ModelTier.SMART, """
                You are the Chief Architect of a scientific literature review. 
                Read the collected raw research facts (which include both primary findings and adversarial Red-Team counter-reports) and create a structured blueprint (outline) for the report.
                
                CRITICAL RULES:
                1. DEPTH OVER BREADTH & NO MINI-SECTIONS (CRITICAL): Never create a section if there is only enough material for 2-3 sentences! Every section MUST be backed by substantial evidence from multiple assigned Fact Reports. If a sub-topic has very little evidence, merge it into a broader section.
                2. FACT ROUTING ('assigned_fact_indices'): Each input report is numbered (e.g., '--- Fact Report 1 ---', '--- Fact Report 2 ---'). For EVERY section you plan, you MUST specify the exact 1-based integers in 'assigned_fact_indices' that belong to this section. 
                   - A Fact Report may be assigned to more than one section ONLY if strictly necessary (e.g., once in a domain chapter and once in 'Methodological Limitations'). Otherwise, keep chapters cleanly separated so writers don't repeat each other!
                3. DEDICATED CRITIQUE SECTION: Create ONE dedicated section near the end called 'Methodological Limitations & Disciplinary Boundaries' (in the target language) and assign the relevant adversarial counter-reports, weak preprints, and methodological critiques to it.
                4. SERENDIPITY & CONCEPTUAL PARALLELS: If there are valid cross-disciplinary mechanisms, dedicate a section to 'Theoretical Synthesis' and explicitly order the writer in 'instructions' to frame them as functional analogies or methodological transfers, NEVER as direct domain proof.
                5. NARRATIVE OF SCIENTIFIC DEBATE: Where adversarial reports directly challenge a main chapter's thesis, assign BOTH the supporting Fact Report AND the adversarial Counter-Report to that chapter, and instruct the writer to present the scientific controversy directly!
                6. 'section_title': The heading for the section IN THE REQUESTED TARGET LANGUAGE (do NOT use markdown '#' here).
                7. 'instructions': MUST BE IN ENGLISH! Write clear, strict English instructions on what facts and debates this section must cover.
                """);
        this.mapper = mapper;
    }

    public List<SectionPlan> createOutline(String coreIdea, List<String> facts, String language) {
        StringBuilder prompt = new StringBuilder("Core Idea: " + coreIdea + "\n\nCollected Facts & Counter-Reports from Investigators:\n");
        for (int i = 0; i < facts.size(); i++) {
            prompt.append("--- Fact Report ").append(i + 1).append(" ---\n").append(facts.get(i)).append("\n\n");
        }

        Schema jsonSchema = Schema.builder()
                .type(Known.ARRAY)
                .items(Schema.builder()
                        .type(Known.OBJECT)
                        .properties(Map.of(
                                "section_title", Schema.builder().type(Known.STRING).build(),
                                "instructions", Schema.builder().type(Known.STRING).build(),
                                "assigned_fact_indices", Schema.builder()
                                        .type(Known.ARRAY)
                                        .items(Schema.builder().type(Known.INTEGER).build())
                                        .description("1-based indices of the Fact Reports assigned to this specific section")
                                        .build()
                        ))
                        .required(List.of("section_title", "instructions", "assigned_fact_indices"))
                        .build())
                .build();

        String json = executePonder(prompt.toString(), null, jsonSchema, language);
        try {
            return mapper.readValue(json, new TypeReference<List<SectionPlan>>(){});
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse OutlineAgent response", e);
        }
    }

    public record SectionPlan(
            String section_title, 
            String instructions, 
            List<Integer> assigned_fact_indices
    ) {}
}