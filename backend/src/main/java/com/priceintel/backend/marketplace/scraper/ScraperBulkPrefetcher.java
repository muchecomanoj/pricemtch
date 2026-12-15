package com.priceintel.backend.marketplace.scraper;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.utils.Storefront;

import lombok.extern.slf4j.Slf4j;

/**
 * Reads a batch of ASINs through the FastAPI scraper's bulk API
 * ({@code POST /api/bulk}, then {@code GET /api/jobs/{id}}) before a bulk
 * search reaches those rows.
 *
 * <p>The answers are parked here and handed to {@link AmazonScraperClient}
 * when the row asks for its ASIN, so the search itself is unchanged: it simply
 * finds the page already read. Anything the batch did not return — a blocked
 * page, a timeout, a failed job — is not parked, and that row falls back to the
 * ordinary single lookup. A failed batch therefore costs time, never results.</p>
 */
@Slf4j
@Component
public class ScraperBulkPrefetcher {

    /** Answers older than this are not used: a price read half an hour ago is stale. */
    private static final long MAX_AGE_MS = 30 * 60_000L;
    private static final long POLL_EVERY_MS = 2_000;

    private final AmazonScraperProperties props;
    private final RestClient restClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private record Parked(String body, long at) {
    }

    private final Map<String, Parked> parked = new ConcurrentHashMap<>();

    public ScraperBulkPrefetcher(AmazonScraperProperties props,
                                 @Qualifier("amazonScraperBulkRestClient") RestClient restClient) {
        this.props = props;
        this.restClient = restClient;
    }

    /** Whether bulk reading is available: the FastAPI scraper is configured. */
    public boolean applies() {
        return props.isFullyConfigured() && props.isFastApi();
    }

    /**
     * Reads these ASINs on one storefront and parks every answer that came back.
     *
     * @return how many answers were parked
     */
    public int prefetch(Collection<String> asins, String country) {
        String domain = AmazonScraperClient.domainFor(Storefront.normalise(country));
        String region = FastApiScraperTranslator.regionForDomain(domain);
        Set<String> wanted = new LinkedHashSet<>();
        for (String a : asins) {
            if (a != null && !a.isBlank()) {
                wanted.add(a.trim().toUpperCase(Locale.ROOT));
            }
        }
        if (!applies() || region == null || wanted.isEmpty()) {
            return 0;
        }
        long start = System.currentTimeMillis();
        try {
            // wait=true: one request that returns the results once the batch is
            // read. It stays open for the whole batch, which is why bulk calls
            // have their own, longer read timeout.
            JsonNode full = post(Map.of("asins", wanted, "region", region, "wait", true));
            String jobId = full.path("job_id").asText(null);
            if (!full.has("results") && jobId != null) {
                // The service answered before finishing (or ignored wait):
                // follow the job instead of losing the batch.
                full = followJob(jobId, start + 60_000L + wanted.size() * 15_000L);
            }
            int count = 0;
            long now = System.currentTimeMillis();
            for (JsonNode r : full.path("results")) {
                String status = r.path("status").asText("").toLowerCase(Locale.ROOT);
                String asin = r.path("asin").asText("").toUpperCase(Locale.ROOT);
                // Only real answers are parked. A blocked page gets its own
                // second attempt through the single lookup.
                if (wanted.contains(asin) && ("ok".equals(status) || "not_found".equals(status))) {
                    parked.put(key(asin, domain), new Parked(r.toString(), now));
                    count++;
                }
            }
            log.info("Scraper bulk job {}: {} of {} ASIN(s) on {} read in {}ms",
                    jobId, count, wanted.size(), domain, System.currentTimeMillis() - start);
            return count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (RuntimeException e) {
            log.warn("Scraper bulk read failed for {} ASIN(s) on {}: {} — reading them one by one",
                    wanted.size(), domain, e.getMessage());
            return 0;
        }
    }

    /** Polls a bulk job until it finishes or the deadline passes, then fetches its results. */
    private JsonNode followJob(String jobId, long deadline) throws InterruptedException {
        JsonNode job = get("/api/jobs/" + jobId);
        while (!finished(job.path("status").asText(""))) {
            if (System.currentTimeMillis() > deadline) {
                log.warn("Scraper bulk job {} still {} at its deadline — reading what it has",
                        jobId, job.path("status").asText());
                break;
            }
            Thread.sleep(POLL_EVERY_MS);
            job = get("/api/jobs/" + jobId);
        }
        return get("/api/jobs/" + jobId + "?include_results=true");
    }

    /** The parked answer for this ASIN, removed so it is used once; null when there is none. */
    public String take(String asin, String domain) {
        if (asin == null) {
            return null;
        }
        Parked p = parked.remove(key(asin.trim().toUpperCase(Locale.ROOT), domain));
        if (p == null || System.currentTimeMillis() - p.at() > MAX_AGE_MS) {
            return null;
        }
        return p.body();
    }

    private static boolean finished(String status) {
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "completed", "done", "finished", "failed", "error", "cancelled" -> true;
            default -> false;
        };
    }

    private static String key(String asin, String domain) {
        return asin + "@" + domain;
    }

    private JsonNode post(Object body) {
        return parse(restClient.post()
                .uri(props.getBaseUrl() + "/api/bulk")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(String.class));
    }

    private JsonNode get(String path) {
        return parse(restClient.get()
                .uri(props.getBaseUrl() + path)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(String.class));
    }

    private JsonNode parse(String s) {
        try {
            return objectMapper.readTree(s == null ? "{}" : s);
        } catch (Exception e) {
            throw new IllegalStateException("unreadable scraper answer: " + e.getMessage(), e);
        }
    }
}
