package panoptes.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import panoptes.dto.DetailedResult;
import panoptes.dto.ValidatedResult;

class PaperValidationServiceTest {

    private static boolean externalApisReachable;
    private static List<String> openAlexKeys = List.of();
    private static String openAlexEmail = "panoptes-test@example.com";

    @BeforeAll
    static void setup() {
        // Load real OpenAlex keys/email if local application.properties exists (ignored in git)
        Path propsPath = Paths.get("src/main/resources/application.properties");
        if (Files.exists(propsPath)) {
            try (InputStream in = Files.newInputStream(propsPath)) {
                Properties props = new Properties();
                props.load(in);

                String email = props.getProperty("openalex.email", "").trim();
                if (!email.isBlank() && !email.contains("example.com")) {
                    openAlexEmail = email;
                }

                String keysRaw = props.getProperty("openalex.api-keys", "").trim();
                if (!keysRaw.isBlank()) {
                    openAlexKeys = Arrays.stream(keysRaw.split(","))
                            .map(String::trim)
                            .filter(k -> !k.isBlank() && !k.startsWith("DUMMY_"))
                            .toList();
                }
            } catch (Exception ignored) {
                // Fall back to polite-pool defaults
            }
        }

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("api.openalex.org", 443), 3000);
            externalApisReachable = true;
        } catch (Exception e) {
            externalApisReachable = false;
        }
    }

    @Test
    void testValidatesPeerReviewedPaperWithAuthorsVenueAndNormalizedDoi() {
        assumeTrue(externalApisReachable, "Skipping live OpenAlex/Crossref test: api.openalex.org unreachable.");

        PaperValidationService service = new PaperValidationService(openAlexKeys, openAlexEmail);
        DetailedResult knownPaper = new DetailedResult(
                "test-moral-machine",
                "The Moral Machine experiment",
                "This platform gathered 40 million decisions in ten languages from millions of people in 233 countries and territories.",
                0.99,
                "https://www.nature.com/articles/s41586-018-0637-6"
        );

        ValidatedResult result = service.validatePaper(knownPaper);

        assertNotNull(result, "ValidatedResult must not be null.");
        assertTrue(result.isPeerReviewed(), "Nature paper must be recognized as peer-reviewed.");
        assertFalse(result.isRetracted(), "Paper must not be marked retracted.");
        assertNotNull(result.doi(), "DOI must be resolved.");
        assertTrue(result.doi().startsWith("https://doi.org/"), "DOI must be normalized to a full https://doi.org/ URL.");
        assertTrue(result.citationCount() > 100, "Landmark paper should have high citation count.");
        assertNotNull(result.authors(), "Authors should be extracted from OpenAlex metadata.");
        assertNotNull(result.venue(), "Publication venue (Nature) should be extracted.");
    }

    @Test
    void testBlankTitleImmediatelyReturnsConservativeFallback() {
        // Pure offline test (0 API calls) verifying conservative fallback behavior
        PaperValidationService service = new PaperValidationService(List.of(), openAlexEmail);
        DetailedResult blankTitlePaper = new DetailedResult("blank-1", "   ", "Some abstract", 0.5, null);

        ValidatedResult result = service.validatePaper(blankTitlePaper);

        assertNotNull(result, "Fallback must return a non-null ValidatedResult.");
        assertFalse(result.isPeerReviewed(), "Blank-title paper must never be marked peer-reviewed.");
        assertFalse(result.isRetracted(), "Fallback must not falsely flag retraction.");
        assertEquals("No Metadata (Fallback)", result.verificationSource());
    }
}