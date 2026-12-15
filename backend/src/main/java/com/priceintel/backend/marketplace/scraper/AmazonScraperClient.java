package com.priceintel.backend.marketplace.scraper;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.priceintel.backend.exception.MarketplaceApiException;

import lombok.extern.slf4j.Slf4j;

/**
 * Calls the in-house Amazon page scraper.
 *
 * <p>Two services can sit at the base URL ({@code amazon.scraper.api}). The
 * Flask one gets one request at a time: its development server handles a single
 * request and queues the rest, and every call launches a Chrome, so firing
 * several at once would time them all out together. The FastAPI one
 * (amazon-scrapping-tool) is concurrent and paces Amazon itself, so up to
 * {@code amazon.scraper.max-concurrent} calls run in parallel.</p>
 */
@Slf4j
@Component
public class AmazonScraperClient {

    /**
     * Amazon domains by ISO country code. All of them are served by the FastAPI
     * scraper; the Flask one only knows {@link #FLASK_COUNTRIES}.
     */
    private static final Map<String, String> DOMAIN_BY_COUNTRY = Map.ofEntries(
            Map.entry("US", "com"),
            Map.entry("CA", "ca"),
            Map.entry("MX", "com.mx"),
            Map.entry("BR", "com.br"),
            Map.entry("GB", "co.uk"),
            Map.entry("DE", "de"),
            Map.entry("FR", "fr"),
            Map.entry("IT", "it"),
            Map.entry("ES", "es"),
            Map.entry("NL", "nl"),
            Map.entry("SE", "se"),
            Map.entry("PL", "pl"),
            Map.entry("BE", "com.be"),
            Map.entry("TR", "com.tr"),
            Map.entry("AE", "ae"),
            Map.entry("SA", "sa"),
            Map.entry("EG", "eg"),
            Map.entry("IN", "in"),
            Map.entry("JP", "co.jp"),
            Map.entry("AU", "com.au"),
            Map.entry("SG", "sg"));

    private static final Set<String> FLASK_COUNTRIES = Set.of("US", "CA", "GB", "DE", "IN");

    /** How long a caller waits for the queue before giving up. */
    private static final long QUEUE_WAIT_SECONDS = 120;

    private final AmazonScraperProperties props;
    private final RestClient restClient;
    private final ScraperBulkPrefetcher prefetcher;
    private final Semaphore slots;

    public AmazonScraperClient(AmazonScraperProperties props,
                               @Qualifier("amazonScraperRestClient") RestClient restClient,
                               ScraperBulkPrefetcher prefetcher) {
        this.props = props;
        this.restClient = restClient;
        this.prefetcher = prefetcher;
        this.slots = new Semaphore(
                props.isFastApi() ? Math.max(1, props.getMaxConcurrent()) : 1, true);
    }

    /** The service's domain for a country code, or null where it has none. */
    public static String domainFor(String countryCode) {
        if (countryCode == null || countryCode.isBlank()) {
            return null;
        }
        return DOMAIN_BY_COUNTRY.get(countryCode.trim().toUpperCase(Locale.ROOT));
    }

    /** Whether the configured service can read this country's storefront. */
    public static boolean serves(String countryCode, boolean fastApi) {
        return domainFor(countryCode) != null
                && (fastApi || FLASK_COUNTRIES.contains(countryCode.trim().toUpperCase(Locale.ROOT)));
    }

    /** The country code a returned domain belongs to, or null. */
    public static String countryForDomain(String domain) {
        if (domain == null) {
            return null;
        }
        String d = domain.trim().toLowerCase(Locale.ROOT);
        return DOMAIN_BY_COUNTRY.entrySet().stream()
                .filter(e -> e.getValue().equals(d))
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
    }

    /**
     * One ASIN from one storefront.
     *
     * @return the raw JSON body, or null when the service has the ASIN on no
     *         marketplace (its 404). Not found is an answer, not a failure.
     */
    public String getProduct(String asin, String domain) {
        return getProduct(asin, domain, true);
    }

    /**
     * As {@link #getProduct(String, String)}, choosing whether the scraper also
     * opens the "other sellers" panel. That panel costs ~10-15s a call — most
     * of it waiting on listings that turn out to have no offers — and only the
     * offers read uses what it returns, so searches pass false.
     */
    public String getProduct(String asin, String domain, boolean includeOtherSellers) {
        if (!props.isFullyConfigured()) {
            throw new MarketplaceApiException(
                    "The Amazon scraper is not configured. Set amazon.scraper.enabled=true "
                            + "and amazon.scraper.base-url.");
        }
        if (props.isFastApi() && FastApiScraperTranslator.regionForDomain(domain) == null) {
            throw new MarketplaceApiException("The Amazon scraper does not read amazon." + domain + ".");
        }
        if (props.isFastApi() && prefetcher != null) {
            // Already read by a bulk-search batch: no second trip to Amazon.
            String parked = prefetcher.take(asin, domain);
            if (parked != null) {
                String body = FastApiScraperTranslator.toFlaskShape(parked, domain);
                log.info("Amazon scraper (fastapi bulk) {} {} on {}",
                        body == null ? "did not find" : "returned", asin, domain);
                return body;
            }
        }
        boolean acquired;
        try {
            acquired = slots.tryAcquire(QUEUE_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MarketplaceApiException("Interrupted waiting for the Amazon scraper", e);
        }
        if (!acquired) {
            throw new MarketplaceApiException(
                    "The Amazon scraper is busy — the queue did not clear within " + QUEUE_WAIT_SECONDS + "s.");
        }
        long start = System.currentTimeMillis();
        try {
            if (props.isFastApi()) {
                String region = FastApiScraperTranslator.regionForDomain(domain);
                String raw = restClient.get()
                        .uri(props.getBaseUrl() + "/api/product/{asin}?region={region}",
                                asin.trim().toUpperCase(Locale.ROOT), region)
                        .accept(MediaType.APPLICATION_JSON)
                        .retrieve()
                        .body(String.class);
                String body = FastApiScraperTranslator.toFlaskShape(raw, domain);
                log.info("Amazon scraper (fastapi) {} {} on {} in {}ms",
                        body == null ? "did not find" : "returned", asin, domain,
                        System.currentTimeMillis() - start);
                return body;
            }
            String body = restClient.post()
                    .uri(props.getBaseUrl() + "/api/product")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("asin", asin, "domain", domain,
                            "include_other_sellers", includeOtherSellers))
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            log.info("Amazon scraper returned {} on {} in {}ms",
                    asin, domain, System.currentTimeMillis() - start);
            return body;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                log.info("Amazon scraper: {} is on none of its marketplaces ({}ms)",
                        asin, System.currentTimeMillis() - start);
                return null;
            }
            throw new MarketplaceApiException("Amazon scraper HTTP "
                    + e.getStatusCode().value() + ": " + truncate(e.getResponseBodyAsString()), e);
        } catch (ResourceAccessException e) {
            // A browser-driven call is slow by nature; a timeout here usually
            // means the service is queueing, not that the ASIN is unavailable.
            throw new MarketplaceApiException(
                    "Amazon scraper unreachable or too slow: " + e.getMessage(), e);
        } finally {
            slots.release();
        }
    }

    private String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
