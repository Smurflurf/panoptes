package panoptes.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import panoptes.dto.DetailedResult;
import panoptes.dto.ValidatedResult;

class CitationUtilTest {

    @Test
    void testEnrichCiteTagsPreservesApostrophesInQuotes() {
        DetailedResult raw = new DetailedResult("p-1", "Parkinson Model", "Full abstract.", 0.9, "https://example.org/1");
        ValidatedResult vr = new ValidatedResult(raw, "https://doi.org/10.1000/test", true, 45, false, 2023, "OpenAlex", "Doe et al.", "Nature");

        String input = "Clinical outcomes improved <cite id=\"p-1\" quote=\"The author's model reduces Parkinson's symptoms by 40%.\"></cite>.";

        String enriched = CitationUtil.enrichCiteTags(input, Map.of("p-1", vr));

        assertTrue(enriched.contains("year=\"2023\""), "Should inject publication year.");
        assertTrue(enriched.contains("peer_reviewed=\"YES\""), "Should inject peer-review flag.");
        assertTrue(enriched.contains("citations=\"45\""), "Should inject citation count.");
        assertTrue(enriched.contains("The author's model reduces Parkinson's symptoms by 40%."),
                "Apostrophes inside double-quoted attributes must NOT truncate the quote.");
    }

    @Test
    void testEnrichCiteTagsHandlesSelfClosingTagsAndMathInequalities() {
        DetailedResult raw = new DetailedResult("p-2", "Statistical Shift", "Abstract.", 0.85, "https://example.org/2");
        ValidatedResult vr = new ValidatedResult(raw, null, false, 0, false, 2026, "OpenAlex", "A. Researcher", "arXiv");

        String input = "Significant shift observed <cite id=\"p-2\" quote=\"Result reached significance (p<0.001).\" />.";

        String enriched = CitationUtil.enrichCiteTags(input, Map.of("p-2", vr));

        assertTrue(enriched.contains("peer_reviewed=\"NO\""), "Preprint must be marked peer_reviewed=NO.");
        assertTrue(enriched.contains("p&lt;0.001"), "Angle brackets inside quote should be escaped for downstream XML safety.");
        assertFalse(enriched.contains("/>"), "Self-closing tag should be normalized to standard <cite ...></cite>.");
    }
}