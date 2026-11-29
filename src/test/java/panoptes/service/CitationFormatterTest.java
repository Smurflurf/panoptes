package panoptes.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import panoptes.dto.DetailedResult;
import panoptes.dto.ValidatedResult;

class CitationFormatterTest {

    @Test
    void testFuzzyMatchHandlesStopwordsCleanly() {
        assertTrue(
            CitationFormatter.isFuzzyMatch("The structure of the universe", "Structure of universe"),
            "Titles with 100% non-stopword overlap should match."
        );
    }

    @Test
    void testFuzzyMatchRejectsShortSubstringAgainstLongTitle() {
        assertFalse(
            CitationFormatter.isFuzzyMatch(
                "Natural Selection",
                "Conjugate gradient natural selection for machine learning models"
            ),
            "Short titles must not falsely match much longer unrelated titles."
        );
    }

    @Test
    void testFormatReportHandlesAngleBracketsInsideQuotes() {
        DetailedResult raw = new DetailedResult("225", "Geopolitical Bias in LLMs", "Summary text.", 0.9, "https://example.org/225");
        ValidatedResult validated = new ValidatedResult(raw, "10.48550/arxiv.2602.00001", false, 5, false, 2026, "OpenAlex", "Jane Doe", "arXiv");

        String draft = "Post-trained models shift significantly <cite id=\"225\" quote=\"The post-trained chat variant is at +2.91 (p<10^-4), an 18x shift in odds.\"></cite>.";

        String formatted = CitationFormatter.formatReport(draft, Map.of("225", validated));

        assertTrue(formatted.contains(">[1]</a>"), "Citation containing '<' inside quote attribute must be formatted.");
        assertTrue(formatted.contains("p<10^-4"), "Exact quote with mathematical '<' should appear in references.");
        assertFalse(formatted.contains("<cite"), "No raw <cite> tag should remain in formatted output.");
    }

    @Test
    void testFormatReportDoesNotSwallowSectionHeaderOnMalformedExecutiveCitation() {
        DetailedResult paper1 = new DetailedResult("p1", "Moral Foundations of LLMs", "MFT abstract.", 0.95, "https://example.org/p1");
        ValidatedResult vr1 = new ValidatedResult(paper1, "https://doi.org/10.18653/v1/2024.emnlp-main.982", true, 211, false, 2024, "OpenAlex", "Abdulhai et al.", "EMNLP");

        // Simulates a truncated/unclosed <cite tag at the end of Executive Answer before "---" and Section 1
        String brokenDraft = """
                > **Executive Answer:**
                > Frontier models achieve 55% to 65% accuracy <cite id="199" quote="truncated without closing

                ---

                ## Moral Evaluation Paradigms

                The first paradigm evaluates LLMs via Moral Foundations Theory <cite id="p1" quote="MFT decomposes human moral reasoning into five factors."></cite>.
                """;

        String formatted = CitationFormatter.formatReport(brokenDraft, Map.of("p1", vr1));

        assertTrue(formatted.contains("\n\n---\n\n"), "Horizontal divider after Executive Answer must never be swallowed.");
        assertTrue(formatted.contains("## Moral Evaluation Paradigms"), "Section 1 heading must survive intact.");
        assertTrue(formatted.contains("The first paradigm evaluates LLMs via Moral Foundations Theory"), "Opening sentence of Section 1 must survive intact.");
        assertTrue(formatted.contains(">[1]</a>"), "Valid citation in Section 1 must still be numbered and linked.");
    }

    @Test
    void testFormatReportRendersAuthorsVenueAndNormalizedCrossrefDoi() {
        DetailedResult raw = new DetailedResult("44", "Are Cluster Validity Measures (In)valid?", "Cluster abstract.", 0.91, null);
        // Bare Crossref DOI (without https://doi.org/) and null contentUrl -> should fall back to full DOI URL
        ValidatedResult vr = new ValidatedResult(raw, "10.1016/j.ins.2021.10.004", true, 82, false, 2021, "Crossref (Bibliographic Search)", "John Smith, Alice Lee", "Information Sciences");

        String draft = "Composite indices align poorly with expert knowledge <cite id=\"44\" quote=\"Many indices match expert knowledge poorly.\"></cite>.";

        String formatted = CitationFormatter.formatReport(draft, Map.of("44", vr));

        assertTrue(formatted.contains("https://doi.org/10.1016/j.ins.2021.10.004"), "Bare DOIs must be normalized to full https://doi.org/ URLs.");
        assertTrue(formatted.contains("John Smith, Alice Lee"), "Authors should be rendered in the bibliography.");
        assertTrue(formatted.contains("<strong>Information Sciences</strong>"), "Publication venue should be rendered cleanly.");
        assertFalse(formatted.contains("href=\"#\""), "Should use DOI URL instead of dead '#' fallback when contentUrl is null.");
    }

    @Test
    void testFormatReportNormalizesEnDashInCitationIds() {
        DetailedResult raw = new DetailedResult("paper-42", "Robust Normalization", "Abstract.", 0.88, "https://example.org/42");
        ValidatedResult vr = new ValidatedResult(raw, "https://doi.org/10.1000/xyz", true, 12, false, 2024, "OpenAlex", "A. Author", "NeurIPS");

        // En-dash (–) instead of hyphen (-) inside ID
        String draft = "Normalization prevents unknown sources <cite id=\"paper–42\" quote=\"Abstract.\"></cite>.";

        String formatted = CitationFormatter.formatReport(draft, Map.of("paper-42", vr));

        assertTrue(formatted.contains("Robust Normalization"), "En-dash ID should resolve cleanly against hyphenated DB key.");
        assertFalse(formatted.contains("Unknown Source"), "Must not fall back to Unknown Source.");
    }
}