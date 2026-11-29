package panoptes.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;

import panoptes.dto.DetailedResult;
import panoptes.dto.ValidatedResult;

/**
 * An epistemic validation service that grounds semantic search results in hard academic metadata.
 * <p>
 * Queries OpenAlex and cross-checks ambiguous/preprint records against Crossref. Extracts
 * empirical metadata () without extra API calls.
 * </p>
 * <p>
 * Before a paper from the Ideenatlas can be used by the AI agents, this service queries the
 * <a href="https://openalex.org/">OpenAlex API</a> to retrieve its empirical metadata (DOI, peer-review status, 
 * citation count, publication year, retraction status, authors, and publication venue), and, where OpenAlex's 
 * own answer is ambiguous or absent, cross-checks against <a href="https://api.crossref.org">Crossref</a>.
 * </p>
 * <p>
 * <b>Why the Crossref cross-check exists:</b> OpenAlex frequently indexes a preprint (arXiv, bioRxiv, ...)
 * as a separate work record from its later peer-reviewed publication, and does not always link the two.
 * A naive single-source lookup will then report a paper as "not peer-reviewed" indefinitely, even years
 * after it was published in a refereed venue. This service treats that outcome as "unresolved, worth a
 * second look" rather than as ground truth, and actively tries to resolve it via (a) Crossref's
 * "is-preprint-of" relation metadata on the preprint's own DOI, and (b) a bibliographic title search
 * restricted to peer-reviewed types.
 * </p>
 * <p>
 * To prevent the LLM from hallucinating connections, this service implements strict string-matching
 * and Jaccard similarity checks to ensure the returned metadata matches the original paper precisely.
 * If a paper is retracted or unverified, it is either flagged or discarded.
 * </p>
 */
@Service
public class PaperValidationService {

    private static final Logger log = LoggerFactory.getLogger(PaperValidationService.class);

    /** OpenAlex + Crossref "type" values that count as genuinely peer-reviewed venues. */
    private static final Set<String> PEER_REVIEWED_TYPES = Set.of(
            "article", "review", "conference-paper", "data-paper", "software-paper", // OpenAlex
            "journal-article", "proceedings-article" // Crossref naming variants
    );

    /** Known preprint DOI prefixes that OpenAlex sometimes mislabels as type="article". */
    private static final List<String> PREPRINT_DOI_PREFIXES = List.of(
            "10.48550/arxiv",
            "10.1101/",          // bioRxiv / medRxiv
            "10.2139/ssrn",      // SSRN
            "10.31234/osf.io",   // PsyArXiv / OSF Preprints
            "10.31219/osf.io",   // OSF Preprints
            "10.20944/preprints",// Preprints.org
            "10.26434/chemrxiv", // ChemRxiv
            "10.21203/rs.",      // Research Square
            "10.64898/"          // bioRxiv newer prefix
    );

    private static final Set<String> PEER_REVIEWED_SOURCE_TYPES = Set.of("journal", "conference");

    private static final Duration TTL_CONFIRMED_PEER_REVIEWED = Duration.ofDays(180);
    private static final Duration TTL_UNCONFIRMED_OR_PREPRINT = Duration.ofDays(14);

    private final RestClient openAlexClient;
    private final RestClient crossrefClient;
    private final ConcurrentHashMap<String, CacheEntry> validationCache = new ConcurrentHashMap<>();
    private final List<String> apiKeys;
    private final AtomicInteger keyCounter = new AtomicInteger(0);

    private record CacheEntry(ValidatedResult result, Instant validUntil) {
        boolean isExpired() {
            return Instant.now().isAfter(validUntil);
        }
    }

    /** Result of a Crossref/OpenAlex reconciliation attempt: a peer-reviewed counterpart was found. */
    private record ReconciliationResult(String doi, int citations, boolean isRetracted, Integer year, String authors, String venue) {
    }

    /** Result of scanning OpenAlex's title-search hits for the best available candidate. */
    private static final class MatchResult {
        JsonNode bestOverall;
        boolean peerReviewedFound;
    }

    public PaperValidationService(
            @Value("${openalex.api-keys:}") List<String> apiKeys,
            @Value("${openalex.email:}") String email) {
        this.apiKeys = (apiKeys == null) ? List.of() : apiKeys.stream()
                .map(String::trim)
                .filter(k -> !k.isBlank() && !k.startsWith("DUMMY_") && !k.startsWith("YOUR_"))
                .toList();

        RestClient.Builder openAlexBuilder = RestClient.builder().baseUrl("https://api.openalex.org");
        if (email != null && !email.isBlank()) {
            openAlexBuilder.defaultHeader("User-Agent", "mailto:" + email.trim());
        }
        this.openAlexClient = openAlexBuilder.build();

        RestClient.Builder crossrefBuilder = RestClient.builder().baseUrl("https://api.crossref.org");
        if (email != null && !email.isBlank()) {
            crossrefBuilder.defaultHeader("User-Agent", "PanoptesValidator/1.0 (mailto:" + email.trim() + ")");
        }
        this.crossrefClient = crossrefBuilder.build();
    }

    public ValidatedResult validatePaper(DetailedResult result) {
        CacheEntry cached = validationCache.get(result.id());
        if (cached != null && !cached.isExpired()) {
            return cached.result();
        }

        ValidatedResult fresh = doValidate(result);
        Duration ttl = (fresh.isPeerReviewed() && fresh.doi() != null)
                ? TTL_CONFIRMED_PEER_REVIEWED
                : TTL_UNCONFIRMED_OR_PREPRINT;
        validationCache.put(result.id(), new CacheEntry(fresh, Instant.now().plus(ttl)));
        return fresh;
    }

    public void invalidate(String resultId) {
        validationCache.remove(resultId);
    }

    @Scheduled(fixedRate = 6, timeUnit = TimeUnit.HOURS)
    void evictExpiredCacheEntries() {
        validationCache.entrySet().removeIf(e -> e.getValue().isExpired());
    }

    private ValidatedResult doValidate(DetailedResult result) {
        String rawTitle = result.title();
        if (rawTitle == null || rawTitle.isBlank()) {
            return fallback(result);
        }

        String queryFull = normalizeForQuery(rawTitle);
        String queryShort = shortQuery(rawTitle, queryFull);

        int maxRetries = Math.max(4, apiKeys.isEmpty() ? 4 : apiKeys.size() * 2);

        for (int attempt = 0; attempt < maxRetries; attempt++) {
            String currentKey = apiKeys.isEmpty() ? null : apiKeys.get(keyCounter.getAndIncrement() % apiKeys.size());

            try {
                JsonNode response = fetchOpenAlex(queryFull, currentKey);
                if (isEmpty(response) && !queryShort.equals(queryFull)) {
                    response = fetchOpenAlex(queryShort, currentKey);
                }

                if (isEmpty(response)) {
                    ReconciliationResult r = crossrefBibliographicFallback(rawTitle);
                    sleepQuietly(100);
                    return r != null
                            ? buildResult(result, r.doi(), true, r.citations(), r.isRetracted(), r.year(),
                                    "Crossref (Bibliographic Search)", r.authors(), r.venue())
                            : fallback(result);
                }

                MatchResult match = pickBestMatch(rawTitle, response.path("results"));
                if (match.bestOverall == null) {
                    ReconciliationResult r = crossrefBibliographicFallback(rawTitle);
                    sleepQuietly(100);
                    return r != null
                            ? buildResult(result, r.doi(), true, r.citations(), r.isRetracted(), r.year(),
                                    "Crossref (Bibliographic Search)", r.authors(), r.venue())
                            : fallback(result);
                }

                if (!match.peerReviewedFound) {
                    ReconciliationResult reconciled = reconcileWithPublishedVersion(rawTitle, match.bestOverall, currentKey);
                    if (reconciled != null) {
                        sleepQuietly(100);
                        String authors = reconciled.authors() != null ? reconciled.authors() : extractOpenAlexAuthors(match.bestOverall);
                        String venue = reconciled.venue() != null ? reconciled.venue() : extractOpenAlexVenue(match.bestOverall);
                        return buildResult(result, reconciled.doi(), true, reconciled.citations(),
                                reconciled.isRetracted(), reconciled.year(), "Crossref (Reconciled)", authors, venue);
                    }
                }

                sleepQuietly(100);
                return buildResult(
                        result,
                        textOrNull(match.bestOverall, "doi"),
                        match.peerReviewedFound,
                        match.bestOverall.path("cited_by_count").asInt(0),
                        match.bestOverall.path("is_retracted").asBoolean(false),
                        match.bestOverall.hasNonNull("publication_year")
                                ? match.bestOverall.path("publication_year").asInt()
                                : null,
                        "OpenAlex",
                        extractOpenAlexAuthors(match.bestOverall),
                        extractOpenAlexVenue(match.bestOverall));

            } catch (HttpClientErrorException.TooManyRequests e) {
                long waitMs = retryAfterMillis(e).orElse(1000L * (attempt + 1));
                log.warn("OpenAlex 429 rate limited, backing off {} ms (attempt {}/{})", waitMs, attempt + 1, maxRetries);
                sleepQuietly(waitMs + ThreadLocalRandom.current().nextLong(250));
            } catch (HttpClientErrorException.BadRequest e) {
                log.warn("OpenAlex 400 Bad Request. Unsupported characters in title: '{}'", queryFull);
                break;
            } catch (HttpServerErrorException e) {
                log.warn("OpenAlex server error ({}/{}): {} - retrying", attempt + 1, maxRetries, e.getMessage());
                sleepQuietly(500L * (attempt + 1) + ThreadLocalRandom.current().nextLong(250));
            } catch (Exception e) {
                log.warn("OpenAlex API error ({}/{}): '{}' - retrying", attempt + 1, maxRetries, e.toString());
                sleepQuietly(500L * (attempt + 1));
            }
        }

        log.warn("Exhausted retries validating '{}', returning conservative fallback (no metadata).", rawTitle);
        return fallback(result);
    }

    private MatchResult pickBestMatch(String rawTitle, JsonNode resultsArray) {
        MatchResult mr = new MatchResult();
        JsonNode firstNonPeerMatch = null;

        for (int j = 0; j < Math.min(resultsArray.size(), 50); j++) {
            JsonNode candidate = resultsArray.get(j);
            String candidateTitle = candidate.path("title").asText("");

            if (!isStrictTitleMatch(rawTitle, candidateTitle)) {
                continue;
            }

            if (isPeerReviewedType(candidate)) {
                mr.bestOverall = candidate;
                mr.peerReviewedFound = true;
                break;
            }

            if (firstNonPeerMatch == null) {
                firstNonPeerMatch = candidate;
            }
        }

        if (mr.bestOverall == null) {
            mr.bestOverall = firstNonPeerMatch;
        }
        return mr;
    }

    /**
     * Checks both OpenAlex type AND locations so pure arXiv/bioRxiv/SSRN preprints
     * mislabeled by OpenAlex as type="article" are NOT falsely marked as peer-reviewed.
     */
    private boolean isPeerReviewedType(JsonNode candidate) {
        String type = candidate.path("type").asText("");
        if (!PEER_REVIEWED_TYPES.contains(type)) {
            return false;
        }

        String doi = textOrNull(candidate, "doi");
        if (doi != null && doi.toLowerCase().contains("d41586")) {
            return false; // Nature News / editorial
        }

        // If the DOI belongs to a preprint server (e.g. arXiv), require a confirmed journal/conference location
        if (isPreprintDoi(doi)) {
            return hasPeerReviewedLocation(candidate);
        }

        // If primary location is strictly a repository and no journal/conference exists anywhere in locations
        String primarySourceType = candidate.path("primary_location").path("source").path("type").asText("");
        if ("repository".equalsIgnoreCase(primarySourceType) && !hasPeerReviewedLocation(candidate)) {
            return false;
        }

        return true;
    }

    private boolean isPreprintDoi(String doi) {
        if (doi == null || doi.isBlank()) return false;
        String lower = doi.toLowerCase();
        for (String prefix : PREPRINT_DOI_PREFIXES) {
            if (lower.contains(prefix)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPeerReviewedLocation(JsonNode work) {
        JsonNode locations = work.path("locations");
        if (!locations.isArray()) return false;
        for (JsonNode loc : locations) {
            String sourceType = loc.path("source").path("type").asText("").toLowerCase();
            if (PEER_REVIEWED_SOURCE_TYPES.contains(sourceType)) {
                return true;
            }
        }
        return false;
    }

    private ReconciliationResult reconcileWithPublishedVersion(String rawTitle, JsonNode preprintCandidate, String openAlexKey) {
        String preprintDoi = textOrNull(preprintCandidate, "doi");

        if (preprintDoi != null) {
            try {
                JsonNode crossrefWork = crossrefWorkByDoi(preprintDoi);
                JsonNode relation = crossrefWork.path("message").path("relation").path("is-preprint-of");
                if (relation.isArray() && !relation.isEmpty()) {
                    String publishedDoi = relation.get(0).path("id").asText(null);
                    if (publishedDoi != null) {
                        ReconciliationResult r = lookupOpenAlexByDoi(publishedDoi, openAlexKey);
                        if (r != null) {
                            log.info("Reconciled '{}': preprint {} -> published version {} (Crossref relation)",
                                    rawTitle, preprintDoi, publishedDoi);
                            return r;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Crossref relation lookup failed for {}: {}", preprintDoi, e.toString());
            }
        }

        return crossrefBibliographicFallback(rawTitle);
    }

    private ReconciliationResult crossrefBibliographicFallback(String rawTitle) {
        try {
            JsonNode search = crossrefBibliographicSearch(rawTitle);
            JsonNode items = search.path("message").path("items");
            for (JsonNode item : items) {
                String candidateTitle = (item.path("title").isArray() && item.path("title").size() > 0)
                        ? item.path("title").get(0).asText("")
                        : "";
                if (isStrictTitleMatch(rawTitle, candidateTitle)) {
                    String doi = item.path("DOI").asText(null);
                    if (isPreprintDoi(doi)) continue;
                    int citations = item.path("is-referenced-by-count").asInt(0);
                    Integer year = extractCrossrefYear(item);
                    String authors = extractCrossrefAuthors(item);
                    String venue = extractCrossrefVenue(item);
                    log.info("Reconciled '{}' -> {} via Crossref bibliographic search", rawTitle, doi);
                    return new ReconciliationResult(doi, citations, false, year, authors, venue);
                }
            }
        } catch (Exception e) {
            log.debug("Crossref bibliographic search failed for '{}': {}", rawTitle, e.toString());
        }
        return null;
    }

    private ReconciliationResult lookupOpenAlexByDoi(String doi, String openAlexKey) {
        try {
            String bareDoi = doi.replaceFirst("(?i)^https?://doi\\.org/", "");
            RestClient.RequestHeadersSpec<?> request = openAlexClient.get()
                    .uri("/works/https://doi.org/" + bareDoi);
            if (openAlexKey != null && !openAlexKey.isBlank()) {
                request = request.header("Authorization", "Bearer " + openAlexKey.trim());
            }
            JsonNode work = request.retrieve().body(JsonNode.class);

            if (work == null || !isPeerReviewedType(work)) {
                return null;
            }
            return new ReconciliationResult(
                    work.path("doi").asText(doi),
                    work.path("cited_by_count").asInt(0),
                    work.path("is_retracted").asBoolean(false),
                    work.hasNonNull("publication_year") ? work.path("publication_year").asInt() : null,
                    extractOpenAlexAuthors(work),
                    extractOpenAlexVenue(work));
        } catch (Exception e) {
            log.debug("OpenAlex DOI lookup failed for {}: {}", doi, e.toString());
            return null;
        }
    }

    private JsonNode crossrefWorkByDoi(String doi) {
        String bareDoi = doi.replaceFirst("(?i)^https?://doi\\.org/", "");
        return crossrefClient.get()
                .uri("/works/" + bareDoi)
                .retrieve()
                .body(JsonNode.class);
    }

    /** Uses UriBuilder so Spring encodes UTF-8 characters (Poincaré, Nyström) cleanly ONCE without double-encoding. */
    private JsonNode crossrefBibliographicSearch(String rawTitle) {
        String cleanTitle = normalizeForQuery(rawTitle);
        return crossrefClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/works")
                        .queryParam("query.bibliographic", cleanTitle)
                        .queryParam("filter", "type:journal-article,type:proceedings-article")
                        .queryParam("rows", 5)
                        .build())
                .retrieve()
                .body(JsonNode.class);
    }

    /** Uses UriBuilder so Spring encodes UTF-8 characters cleanly ONCE without double-encoding. */
    private JsonNode fetchOpenAlex(String query, String currentKey) {
        RestClient.RequestHeadersSpec<?> request = openAlexClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/works")
                        .queryParam("filter", "title.search:" + query)
                        .queryParam("sort", "cited_by_count:desc")
                        .queryParam("per-page", 50)
                        .build());

        if (currentKey != null && !currentKey.isBlank()) {
            request = request.header("Authorization", "Bearer " + currentKey.trim());
        }
        return request.retrieve().body(JsonNode.class);
    }

    private Integer extractCrossrefYear(JsonNode item) {
        for (String field : List.of("published", "published-print", "published-online", "issued")) {
            JsonNode parts = item.path(field).path("date-parts");
            if (parts.isArray() && !parts.isEmpty() && parts.get(0).isArray() && !parts.get(0).isEmpty()) {
                int year = parts.get(0).get(0).asInt(0);
                if (year > 1900) return year;
            }
        }
        return null;
    }

    private String extractOpenAlexAuthors(JsonNode work) {
        JsonNode authorships = work.path("authorships");
        if (!authorships.isArray() || authorships.isEmpty()) return null;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < Math.min(authorships.size(), 3); i++) {
            String name = authorships.get(i).path("author").path("display_name").asText("").trim();
            if (!name.isBlank()) names.add(name);
        }
        if (names.isEmpty()) return null;
        String joined = String.join(", ", names);
        return authorships.size() > 3 ? joined + " et al." : joined;
    }

    /** Prefers an actual journal/conference venue name over a repository name like arXiv. */
    private String extractOpenAlexVenue(JsonNode work) {
        JsonNode locations = work.path("locations");
        if (locations.isArray()) {
            for (JsonNode loc : locations) {
                String sourceType = loc.path("source").path("type").asText("").toLowerCase();
                if (PEER_REVIEWED_SOURCE_TYPES.contains(sourceType)) {
                    String venueName = loc.path("source").path("display_name").asText("").trim();
                    if (!venueName.isBlank()) return venueName;
                }
            }
        }
        String primaryVenue = work.path("primary_location").path("source").path("display_name").asText("").trim();
        return primaryVenue.isBlank() ? null : primaryVenue;
    }

    private String extractCrossrefAuthors(JsonNode item) {
        JsonNode authors = item.path("author");
        if (!authors.isArray() || authors.isEmpty()) return null;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < Math.min(authors.size(), 3); i++) {
            String given = authors.get(i).path("given").asText("").trim();
            String family = authors.get(i).path("family").asText("").trim();
            String full = (given + " " + family).trim();
            if (!full.isBlank()) names.add(full);
        }
        if (names.isEmpty()) return null;
        String joined = String.join(", ", names);
        return authors.size() > 3 ? joined + " et al." : joined;
    }

    private String extractCrossrefVenue(JsonNode item) {
        JsonNode container = item.path("container-title");
        if (container.isArray() && !container.isEmpty()) {
            String venue = container.get(0).asText("").trim();
            if (!venue.isBlank()) return venue;
        }
        return null;
    }

    /** Ensures every DOI is stored as a full https://doi.org/... URL so HTML links never 404. */
    private String normalizeDoiUrl(String doi) {
        if (doi == null || doi.isBlank()) return null;
        String trimmed = doi.trim();
        if (trimmed.regionMatches(true, 0, "http://doi.org/", 0, 15)) {
            return "https://doi.org/" + trimmed.substring(15);
        }
        if (trimmed.regionMatches(true, 0, "https://doi.org/", 0, 16)) {
            return trimmed;
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed;
        }
        return "https://doi.org/" + trimmed;
    }

    private boolean isEmpty(JsonNode response) {
        return response == null || !response.has("results") || response.path("results").isEmpty();
    }

    private Optional<Long> retryAfterMillis(HttpClientErrorException.TooManyRequests e) {
        List<String> header = e.getResponseHeaders() != null
                ? e.getResponseHeaders().get("Retry-After")
                : null;
        if (header == null || header.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(header.get(0)) * 1000L);
        } catch (NumberFormatException nfe) {
            return Optional.empty();
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private String normalizeForQuery(String rawTitle) {
        return rawTitle.replaceAll("[^\\p{L}\\p{N}\\- ]", "").trim();
    }

    private String shortQuery(String rawTitle, String queryFull) {
        if (rawTitle.contains(":")) {
            String beforeColon = rawTitle.substring(0, rawTitle.indexOf(":")).replaceAll("[^\\p{L}\\p{N}\\- ]", "").trim();
            if (beforeColon.split("\\s+").length >= 3) {
                return beforeColon;
            }
        }
        String[] words = queryFull.split("\\s+");
        return String.join(" ", Arrays.copyOfRange(words, 0, Math.min(words.length, 6)));
    }

    private String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asText() : null;
    }

    private ValidatedResult fallback(DetailedResult result) {
        return new ValidatedResult(result, null, false, 0, false, null, "No Metadata (Fallback)", null, null);
    }

    private ValidatedResult buildResult(DetailedResult result, String doi, boolean isPeerReviewed,
                                        int citations, boolean isRetracted, Integer year,
                                        String source, String authors, String venue) {
        return new ValidatedResult(result, normalizeDoiUrl(doi), isPeerReviewed, citations, isRetracted, year, source, authors, venue);
    }

    private boolean isStrictTitleMatch(String t1, String t2) {
        if (t1 == null || t2 == null) return false;

        // 1. Direct normalized comparison (Unicode-aware, ignores hyphen/punctuation variations like non-linear vs nonlinear)
        String norm1 = t1.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
        String norm2 = t2.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
        if (norm1.equals(norm2)) return true;

        // 2. Token-based Jaccard matching
        Set<String> set1 = new HashSet<>(Arrays.asList(
                t1.toLowerCase().replace("non-", "non").replaceAll("[^\\p{L}\\p{N} ]", " ").trim().split("\\s+")
        ));
        Set<String> set2 = new HashSet<>(Arrays.asList(
                t2.toLowerCase().replace("non-", "non").replaceAll("[^\\p{L}\\p{N} ]", " ").trim().split("\\s+")
        ));

        Set<String> stopWords = Set.of("a", "an", "the", "in", "on", "of", "and", "or", "to", "for", "with", "by", "as", "from");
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
}