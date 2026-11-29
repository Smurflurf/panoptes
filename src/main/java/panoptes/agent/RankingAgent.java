package panoptes.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.Schema;
import com.google.genai.types.Type.Known;

import panoptes.dto.DetailedResult;
import panoptes.dto.ValidatedResult;
import panoptes.llm.GeminiClient;
import panoptes.llm.ModelTier;

/**
 * The critical evaluator of academic sources.
 * <p>
 * The RankingAgent reviews the metadata and abstracts of retrieved papers against a specific 
 * research question. It assigns a relevance score (0-100) based on methodological robustness, 
 * citation count, and conceptual overlap, filtering out irrelevant noise while explicitly 
 * allowing serendipitous, cross-disciplinary matches.
 * Using schemas, the LLM is forced to review all the papers.
 * This uses the results from the ideenatlas.eu api to its fullest extend.
 * </p>
 */
@Service
public class RankingAgent extends AbstractAgent {
    
    private static final Logger log = LoggerFactory.getLogger(RankingAgent.class);
    private final ObjectMapper mapper;

    public RankingAgent(GeminiClient geminiClient, ObjectMapper mapper) {
        super(
            geminiClient, 
            "Ranker", 
            ModelTier.FAST,
            """
            You objectively evaluate the usefulness of academic papers for answering a specific research question.
            CRITICAL RULES - FUNCTIONAL ISOMORPHISM VS. SUPERFICIAL METAPHOR:
            - Direct domain matches with robust methodology score 75-100.
            - Cross-disciplinary papers ONLY score 30-74 if they share a CONCRETE MATHEMATICAL, ALGORITHMIC, or MECHANISTIC ISOMORPHISM (i.e., they functionally solve the exact same structural problem with a transferable method).
            - STRICT ANTI-BS RULE: If a paper from a different field is only metaphorically, linguistically, or superficially similar without a concrete transferable mechanism, you MUST score it below 20 so it gets discarded! Do NOT reward far-fetched analogies.
            """
        );
        this.mapper = mapper;
    }

    public List<RankEvaluation> rankWithValidation(String question, List<ValidatedResult> results, String language) {
        if (results == null || results.isEmpty()) {
            return List.of();
        }

        // Process in batches of 50 so we never have to drop papers for space reasons and don't overflow JSON output
        List<RankEvaluation> allEvaluations = new ArrayList<>();
        int batchSize = 50;

        for (int i = 0; i < results.size(); i += batchSize) {
            List<ValidatedResult> batch = results.subList(i, Math.min(i + batchSize, results.size()));
            allEvaluations.addAll(rankBatch(question, batch, language));
        }

        return allEvaluations;
    }

    private List<RankEvaluation> rankBatch(String question, List<ValidatedResult> batch, String language) {
        StringBuilder prompt = new StringBuilder("Research Question: " + question + "\n\nCandidates:\n");
        
        for (ValidatedResult v : batch) {
            DetailedResult r = v.originalResult();
            prompt.append("ID: ").append(r.id()).append("\n")
                  .append("Title: ").append(r.title()).append("\n")
                  .append("Year: ").append(v.publicationYear() != null ? v.publicationYear() : "Unknown").append("\n")
                  .append("Peer Reviewed: ").append(v.isPeerReviewed() ? "YES" : "NO (Preprint)").append("\n")
                  .append("Citation Count: ").append(v.citationCount()).append("\n")
                  .append("Abstract: ").append(r.summary()).append("\n\n");
        }

        Schema itemSchema = Schema.builder()
            .type(Known.OBJECT)
            .properties(Map.of(
                "id", Schema.builder().type(Known.STRING).build(),
                "score", Schema.builder().type(Known.INTEGER).description("Score from 0 to 100").build()
            ))
            .required(List.of("id", "score"))
            .build();

        Schema jsonSchema = Schema.builder()
                .type(Known.ARRAY)
                .items(itemSchema)
                .build();

        String sysPrompt = """
                You objectively evaluate academic papers based on RELEVANCE, MECHANISTIC EQUIVALENCE, and TRUSTWORTHINESS.
                CRITICAL RULES:
                1. BE CRITICAL OF PEER REVIEW & AGE: If a paper is older than 10 years and has less than 5 citations, heavily PENALIZE its score (drop it to the 10-25 range), unless it is the ONLY paper answering the prompt.
                2. PREPRINTS NEED CITATIONS OR DIRECT PRECISION: If a paper is 'NO (Preprint)', be extra critical of vague claims.
                3. MECHANISM OVER METAPHOR: Only score cross-disciplinary papers >= 30 if the underlying mechanism/math actually does the same thing. Purely metaphorical overlap MUST be scored < 20.
                4. EXHAUSTIVE SCORING: Provide an object containing 'id' and 'score' for EVERY single candidate.
                """;
        
        String json = executePonder(sysPrompt + "\n\n" + prompt.toString(), null, jsonSchema, language);

        try {
            List<Map<String, Object>> parsedList = mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
            return parsedList.stream()
                    .map(map -> new RankEvaluation(String.valueOf(map.get("id")), ((Number) map.get("score")).intValue()))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("CRITICAL PARSE ERROR IN RANKING AGENT! Raw JSON was:\n{}", json, e);
            return List.of(); 
        }
    }
    
    public record RankEvaluation(String id, int score) {}
}