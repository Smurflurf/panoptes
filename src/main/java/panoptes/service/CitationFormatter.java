package panoptes.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import panoptes.dto.ValidatedResult;
import panoptes.util.CitationUtil;

/**
 * A post-processing engine that transforms raw LLM drafts into a formatted academic report.
 * <p>
 * Parses inline XML citation tags ({@code <cite id="123" quote="..."></cite>}), resolves them
 * against the validated paper database, generates hover tooltips, and builds a sequentially
 * numbered academic bibliography including authors, publication venue, peer-review status,
 * citation counts, DOIs, and exact supporting quotes.
 * </p>
 */
public class CitationFormatter {

    // Matches attributes safely: quoted values may contain '<' or '>' (e.g. p<10^-4),
    // but can NEVER cross newlines or another <cite tag.
    private static final String SAFE_ATTRS = "(?:\"(?:(?!</?cite\\b)[^\"\\r\\n])*\"|'(?:(?!</?cite\\b)[^'\\r\\n])*'|(?:(?!</?cite\\b)[^<>\"'\\r\\n]))*";

    private static final Pattern CITE_PATTERN = Pattern.compile(
            "`?\\\\?<cite\\b" + SAFE_ATTRS + "id=[\"']([^\"'\\r\\n<>]+)[\"']" + SAFE_ATTRS + "(?:/>|>(?:(?!</?cite\\b)[^<\\r\\n])*</cite>)`?",
            Pattern.CASE_INSENSITIVE
    );

    static class Reference {
        int index;
        String title;
        String validUrl;
        ValidatedResult vr;
        List<String> quotes = new ArrayList<>();

        public Reference(int index, String title, String validUrl, ValidatedResult vr) {
            this.index = index;
            this.title = title;
            this.validUrl = validUrl;
            this.vr = vr;
        }
    }

    static class PendingReplacement {
        String key;
        int quoteIndex;
        String finalUrl;
        String tooltip;

        public PendingReplacement(String key, int quoteIndex, String finalUrl, String tooltip) {
            this.key = key;
            this.quoteIndex = quoteIndex;
            this.finalUrl = finalUrl;
            this.tooltip = tooltip;
        }
    }

    public static String formatReport(String rawReport, Map<String, ValidatedResult> paperDatabase) {
        if (rawReport == null || rawReport.isBlank()) return rawReport;

        Map<String, ValidatedResult> safeDb = (paperDatabase != null) ? paperDatabase : Map.of();
        Map<String, Reference> bibliography = new LinkedHashMap<>();
        Map<String, PendingReplacement> placeholders = new HashMap<>();
        String processedText = rawReport;

        // 1. Pre-scan main text (after the SilverPlate "---" divider) so main-body citations count up from [1]
        int mainTextStart = processedText.indexOf("\n\n---\n\n");
        if (mainTextStart != -1) {
            mainTextStart += 7;
        } else {
            mainTextStart = 0;
        }

        Matcher preMatcher = CITE_PATTERN.matcher(processedText.substring(mainTextStart));
        while (preMatcher.find()) {
            String id = CitationUtil.normalizeId(preMatcher.group(1));
            ValidatedResult vr = findInDatabase(safeDb, id, null);
            String key = (vr != null) ? vr.originalResult().id() : id;
            String title = resolveTitle(vr);
            String finalUrl = resolveUrl(vr);

            bibliography.computeIfAbsent(key, k -> new Reference(bibliography.size() + 1, title, finalUrl, vr));
        }

        // 2. Replace all <cite> tags across the entire document (Executive Answer + Main Text) with placeholders
        Matcher citeMatcher = CITE_PATTERN.matcher(processedText);
        StringBuffer sb1 = new StringBuffer();

        while (citeMatcher.find()) {
            String id = CitationUtil.normalizeId(citeMatcher.group(1));
            ValidatedResult vr = findInDatabase(safeDb, id, null);

            String key = (vr != null) ? vr.originalResult().id() : id;
            String title = resolveTitle(vr);
            String finalUrl = resolveUrl(vr);

            Reference ref = bibliography.computeIfAbsent(key, k -> new Reference(bibliography.size() + 1, title, finalUrl, vr));

            String fullTag = citeMatcher.group();
            String quote = extractAttr(fullTag, "quote");
            if (quote != null) {
                quote = quote.replace("&quot;", "\"")
                             .replace("&#39;", "'")
                             .replaceAll("[\\r\\n]+", " ")
                             .trim();
            }

            if (quote == null || quote.isBlank()) {
                if (vr != null && vr.originalResult().summary() != null && !vr.originalResult().summary().isBlank()) {
                    quote = vr.originalResult().summary().split("(?<=[.!?])\\s+")[0]
                              .replaceAll("[\\r\\n]+", " ")
                              .trim();
                } else {
                    quote = title;
                }
            }

            int quoteIndex = -1;
            if (quote != null && !quote.isBlank()) {
                if (!ref.quotes.contains(quote)) {
                    ref.quotes.add(quote);
                }
                quoteIndex = ref.quotes.indexOf(quote);
            }

            String tooltipSource = (quote != null && !quote.isBlank()) ? quote : title;
            String escapedTooltip = escapeHtmlAttr(tooltipSource);

            String uuid = UUID.randomUUID().toString();
            placeholders.put(uuid, new PendingReplacement(key, quoteIndex, finalUrl, escapedTooltip));

            citeMatcher.appendReplacement(sb1, uuid);
        }
        citeMatcher.appendTail(sb1);
        processedText = sb1.toString();

        // 3. Swap placeholders with final HTML citation links
        for (Map.Entry<String, PendingReplacement> entry : placeholders.entrySet()) {
            String uuid = entry.getKey();
            PendingReplacement p = entry.getValue();
            Reference ref = bibliography.get(p.key);

            String displayIndex = (p.quoteIndex >= 0 && ref.quotes.size() > 1)
                    ? ref.index + "." + (p.quoteIndex + 1)
                    : String.valueOf(ref.index);

            String replacement = "<a href=\"" + escapeHtmlAttr(p.finalUrl) + "\" target=\"_blank\" class=\"citation-link\" title=\""
                    + p.tooltip + "\" data-tippy-content=\"" + p.tooltip + "\">[" + displayIndex + "]</a>";
            processedText = processedText.replace(uuid, replacement);
        }

        if (bibliography.isEmpty()) return processedText;

        // 4. Build the formatted References bibliography
        StringBuilder finalOutput = new StringBuilder(processedText);
        finalOutput.append("\n\n---\n\n## References\n");

        for (Reference ref : bibliography.values()) {
            String marker = ref.index + ". ";
            String indent = " ".repeat(marker.length());
            String safeMdTitle = ref.title.replace("[", "\\[").replace("]", "\\]");

            if (ref.validUrl != null && !ref.validUrl.isBlank() && !"#".equals(ref.validUrl)) {
                finalOutput.append(marker).append("**[").append(safeMdTitle).append("](")
                           .append(ref.validUrl).append(")**\n");
            } else {
                finalOutput.append(marker).append("**").append(safeMdTitle).append("**\n");
            }

            if (ref.vr != null) {
                // Authors & Publication Venue (Journal / Conference)
                List<String> bibParts = new ArrayList<>();
                if (ref.vr.authors() != null && !ref.vr.authors().isBlank()) {
                    bibParts.add(escapeHtmlText(ref.vr.authors().trim()));
                }
                if (ref.vr.venue() != null && !ref.vr.venue().isBlank()) {
                    bibParts.add("<strong>" + escapeHtmlText(ref.vr.venue().trim()) + "</strong>");
                }
                if (!bibParts.isEmpty()) {
                    finalOutput.append(indent).append("*").append(String.join(" — ", bibParts)).append("*\n");
                }

                // Empirical Metadata Row (Year | Peer-Reviewed | Citations)
                String doiUrl = normalizeDoiUrl(ref.vr.doi());
                List<String> metaParts = new ArrayList<>();

                if (ref.vr.publicationYear() != null && ref.vr.publicationYear() > 0) {
                    metaParts.add("Published: " + ref.vr.publicationYear());
                }

                String sourceTag = (ref.vr.verificationSource() != null && !ref.vr.verificationSource().isBlank())
                        ? " <i>(" + escapeHtmlText(ref.vr.verificationSource()) + ")</i>"
                        : "";

                if (ref.vr.isPeerReviewed()) {
                    if (!doiUrl.isBlank()) {
                        metaParts.add("Peer-Reviewed: <a href=\"" + escapeHtmlAttr(doiUrl) + "\" target=\"_blank\" class=\"meta-yes\">YES</a>" + sourceTag);
                    } else {
                        metaParts.add("Peer-Reviewed: <span class=\"meta-yes\">YES</span>" + sourceTag);
                    }
                } else {
                    metaParts.add("Peer-Reviewed: <span class=\"meta-no\">NO</span>" + sourceTag);
                }

                int cit = ref.vr.citationCount();
                String citClass = cit == 0 ? "meta-cit-bad" : (cit < 10 ? "meta-cit-ok" : "meta-cit-good");
                metaParts.add("Citations: <span class=\"" + citClass + "\">" + cit + "</span>");

                finalOutput.append(indent).append("*").append(String.join(" | ", metaParts)).append("*\n");

                if (!doiUrl.isBlank()) {
                    String cleanDoi = doiUrl.replaceFirst("(?i)^https?://doi\\.org/", "");
                    finalOutput.append(indent).append("*DOI: [").append(cleanDoi).append("](").append(doiUrl).append(")*\n");
                }
            }

            if (!ref.quotes.isEmpty()) {
                finalOutput.append("\n");
                for (int i = 0; i < ref.quotes.size(); i++) {
                    String label = (ref.quotes.size() > 1) ? (ref.index + "." + (i + 1)) : String.valueOf(ref.index);

                    finalOutput.append(indent).append("> **[").append(label).append("]** *\"")
                               .append(ref.quotes.get(i)).append("\"*\n");

                    if (i < ref.quotes.size() - 1) {
                        finalOutput.append(indent).append(">\n").append(indent).append("> ---\n").append(indent)
                                   .append(">\n");
                    }
                }
                finalOutput.append("\n");
            } else {
                finalOutput.append("\n");
            }
        }

        return finalOutput.toString();
    }

    private static String resolveTitle(ValidatedResult vr) {
        if (vr != null && vr.originalResult() != null && vr.originalResult().title() != null && !vr.originalResult().title().isBlank()) {
            return vr.originalResult().title().replaceAll("[\\r\\n]+", " ").trim();
        }
        return "Unknown Source";
    }

    private static String resolveUrl(ValidatedResult vr) {
        if (vr == null) return "#";
        if (vr.originalResult() != null && vr.originalResult().contentUrl() != null && !vr.originalResult().contentUrl().isBlank()) {
            return vr.originalResult().contentUrl().trim();
        }
        String doiUrl = normalizeDoiUrl(vr.doi());
        return !doiUrl.isBlank() ? doiUrl : "#";
    }

    private static String normalizeDoiUrl(String rawDoi) {
        if (rawDoi == null || rawDoi.isBlank()) return "";
        String trimmed = rawDoi.trim();
        if (trimmed.regionMatches(true, 0, "http://doi.org/", 0, 15)) {
            return "https://doi.org/" + trimmed.substring(15);
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        return "https://doi.org/" + trimmed;
    }

    private static String escapeHtmlAttr(String s) {
        if (s == null) return "";
        return s.replace("\"", "&quot;")
                .replace("'", "&#39;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replaceAll("[\\r\\n]+", " ");
    }

    private static String escapeHtmlText(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static ValidatedResult findInDatabase(Map<String, ValidatedResult> db, String id, String title) {
        if (id != null) {
            String normalized = CitationUtil.normalizeId(id);
            if (db.containsKey(normalized)) {
                return db.get(normalized);
            }
            if (db.containsKey(id)) {
                return db.get(id);
            }
        }
        if (title != null && !title.isBlank()) {
            String cleanTarget = title.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
            for (ValidatedResult v : db.values()) {
                if (v.originalResult() == null || v.originalResult().title() == null) continue;
                String cleanDbTitle = v.originalResult().title().replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
                if (cleanDbTitle.contains(cleanTarget) || cleanTarget.contains(cleanDbTitle)) {
                    return v;
                }
                if (isFuzzyMatch(title, v.originalResult().title())) {
                    return v;
                }
            }
        }
        return null;
    }

    public static boolean isFuzzyMatch(String t1, String t2) {
        if (t1 == null || t2 == null) return false;

        String norm1 = t1.toLowerCase().replaceAll("[^a-z0-9]", "");
        String norm2 = t2.toLowerCase().replaceAll("[^a-z0-9]", "");
        if (norm1.equals(norm2)) return true;

        Set<String> set1 = new HashSet<>(Arrays.asList(t1.toLowerCase().replaceAll("[^\\p{L}\\p{N} ]", "").split("\\s+")));
        Set<String> set2 = new HashSet<>(Arrays.asList(t2.toLowerCase().replaceAll("[^\\p{L}\\p{N} ]", "").split("\\s+")));

        Set<String> stopWords = new HashSet<>(Arrays.asList(
            "a", "an", "the", "in", "on", "of", "and", "or", "to", "for", "with", "by", "as", "from",
            "der", "die", "das", "den", "dem", "des", "ein", "eine", "einer", "eines", "im", "am", "um", "und", "oder", "für", "mit", "von", "zu", "auf",
            "el", "la", "los", "las", "un", "una", "unos", "unas", "en", "de", "y", "o", "para", "con", "por",
            "le", "les", "une", "des", "et", "ou", "à", "pour", "avec", "par"
        ));

        set1.removeAll(stopWords);
        set2.removeAll(stopWords);

        if (set1.isEmpty() || set2.isEmpty()) return false;

        int overlap = 0;
        for (String w : set1) {
            if (set2.contains(w)) overlap++;
        }

        double matchScore = (double) overlap / Math.max(set1.size(), set2.size());
        return matchScore >= 0.85;
    }

    private static String extractAttr(String attrs, String attrName) {
        Pattern p = Pattern.compile("\\b" + attrName + "\\s*=\\s*([\"'])(.*?)\\1", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Matcher m = p.matcher(attrs);
        if (m.find()) return m.group(2);
        return null;
    }
}