package panoptes.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import panoptes.dto.DetailedResult;
import panoptes.dto.JsonApiResponseDto;

class IdeenatlasApiClientTest {

    private static final String TEST_QUERY =
            "Machine learning for early syndrome diagnosis aims to solve the intricate task of predicting " +
            "a ground truth label that most often is the outcome of a medical consensus definition applied " +
            "to observed clinical measurements, given clinical measurements observed several hours before.";

    private static boolean apiReachable;

    @BeforeAll
    static void checkNetworkConnectivity() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("ideenatlas.eu", 443), 3000);
            apiReachable = true;
        } catch (Exception e) {
            apiReachable = false;
        }
    }

    @Test
    void testClientSearchReturnsDeduplicatedValidPapers() {
        assumeTrue(apiReachable, "Skipping live Ideenatlas API test: ideenatlas.eu is unreachable (offline or firewall).");

        IdeenatlasApiClient client = new IdeenatlasApiClient();
        List<DetailedResult> results = client.search(TEST_QUERY);

        assertNotNull(results, "Result list must not be null.");
        assertFalse(results.isEmpty(), "Live Ideenatlas search should return relevant papers.");

        Set<String> seenIds = new HashSet<>();
        for (DetailedResult paper : results) {
            assertNotNull(paper.id(), "Every paper must have a non-null ID.");
            assertFalse(paper.id().isBlank(), "Every paper ID must be non-blank.");
            assertTrue(seenIds.add(paper.id()), "IdeenatlasApiClient must deduplicate papers by ID: duplicate " + paper.id());
            assertNotNull(paper.title(), "Every paper must have a title.");
            assertFalse(paper.title().isBlank(), "Every paper title must be non-blank.");
        }

        assertEquals(seenIds.size(), results.size(), "All returned paper IDs must be unique.");
    }

    @Test
    void testRawApiResponseDeserializesAllConceptualTiers() {
        assumeTrue(apiReachable, "Skipping live Ideenatlas API test: ideenatlas.eu is unreachable (offline or firewall).");

        RestClient restClient = RestClient.builder()
                .baseUrl("https://ideenatlas.eu")
                .build();

        JsonApiResponseDto rawResponse = restClient.post()
                .uri("/api/search")
                .body(Map.of("query", TEST_QUERY, "rerank", false))
                .retrieve()
                .body(JsonApiResponseDto.class);

        assertNotNull(rawResponse, "Deserialized JsonApiResponseDto must not be null.");
        assertNotNull(rawResponse.detailedSimilarResults(), "Direct semantic matches list should be present.");
        assertFalse(rawResponse.detailedSimilarResults().isEmpty(), "Direct semantic matches should not be empty.");
    }
}