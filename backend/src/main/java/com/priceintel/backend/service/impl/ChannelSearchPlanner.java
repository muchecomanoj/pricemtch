package com.priceintel.backend.service.impl;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.priceintel.backend.dto.request.ChannelSearchRequest;
import com.priceintel.backend.dto.response.ChannelSearchResponse;
import com.priceintel.backend.dto.response.ChannelSearchResponse.SearchStep;
import com.priceintel.backend.exception.AiException;
import com.priceintel.backend.exception.BadRequestException;
import com.priceintel.backend.marketplace.model.SearchResultItem;
import com.priceintel.backend.utils.MarketplaceUrlParser;
import com.priceintel.backend.utils.Storefront;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs an ad-hoc product search from whatever the caller knows about a product
 * (FR-SRCH-001 to 003): for a single search, and for each row of a bulk file.
 *
 * <p>Works out what is known, from codes, a title, a pasted link or a photo, and
 * hands all of it to {@link AiProductSearchService}, which searches the web. No
 * marketplace API and no page scraper is called from here.</p>
 *
 * <p>Nothing found is written to the shared price history. Those figures are
 * treated as read from the marketplace itself, and an AI's reading is not that.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChannelSearchPlanner {

    /** Codes that name a product, most specific first. */
    private static final List<String> CODES =
            List.of("ASIN", "UPC", "EAN", "GTIN", "MPN", "ITEM_ID", "MARKETPLACE_ID");

    /**
     * Key under which an image-derived query travels with the identifiers.
     *
     * <p>Not an identifier type: it is search words, and the prefix keeps it
     * from ever colliding with a real type name.</p>
     */
    private static final String IMAGE_QUERY_KEY = "__IMAGE_QUERY";

    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 20;

    private final ProductImageSearchService imageSearchService;
    private final ImageDescriptionService imageDescriptionService;
    private final AiProductSearchService aiSearch;

    public ChannelSearchResponse search(ChannelSearchRequest request) {
        if (request == null || !request.hasAnyInput()) {
            throw new BadRequestException(
                    "Provide at least one of: an identifier, a title, a product URL, or an image.");
        }
        String correlationId = UUID.randomUUID().toString();
        List<SearchStep> steps = new ArrayList<>();
        ChannelSearchResponse.ChannelSearchResponseBuilder answer = ChannelSearchResponse.builder()
                .correlationId(correlationId).steps(steps).startedAt(Instant.now()).items(List.of());

        Map<String, String> known = resolveIdentifiers(request, steps);
        Map<String, String> codes = new LinkedHashMap<>();
        String codeType = null;
        for (String type : CODES) {
            String value = blankToNull(known.get(type));
            if (value != null) {
                // Named in words: the AI knows what an ASIN is, not our ITEM_ID.
                codes.put(type.endsWith("_ID") ? "eBay item number" : type, value);
                codeType = codeType == null ? type : codeType;
            }
        }
        String title = blankToNull(request.getTitle());
        if (title == null) {
            title = blankToNull(known.get(IMAGE_QUERY_KEY));
        }
        String brand = blankToNull(request.getBrand());
        String url = blankToNull(request.getUrl());
        if (codes.isEmpty() && title == null && brand == null && url == null) {
            return answer.finishedAt(Instant.now()).status("NO_LISTINGS")
                    .message("Nothing was searched: that image could not be recognised. "
                            + "Try a clearer photo, or search by name.")
                    .build();
        }

        String what = codeType != null ? codeType + " " + known.get(codeType).trim()
                : "title \"" + (title != null ? title : brand != null ? brand : url) + "\"";
        answer.resolvedQuery(what).resolvedIdentifierType(codeType);

        long start = System.currentTimeMillis();
        SearchStep.SearchStepBuilder step = SearchStep.builder()
                .marketplace("WEB").query(what).identifierType(codeType);
        try {
            AiProductSearchService.Found found = aiSearch.search(new AiProductSearchService.Query(
                    codes, title, brand, url, Storefront.normalise(request.getRegion()),
                    ebayOnly(request), limitOf(request), request.isForceRefresh()));
            int matched = found.matches().size();
            int total = matched + found.rejected().size();
            steps.add(step.outcome(total > 0 ? "SUCCESS" : "NO_RESULT").resultCount(total)
                    .fromCache(found.reused()).sourceTimestamp(found.readAt())
                    .durationMs(System.currentTimeMillis() - start)
                    .detail(found.productTitle() == null ? null
                            : "Recognised as \"" + found.productTitle() + "\"")
                    .build());
            log.info("[{}] AI search for {}: {} match(es) of {}", correlationId, what, matched, total);
            return answer
                    // When the web was read, not when the question was repeated.
                    .finishedAt(found.readAt())
                    .items(itemsOf(found)).totalResults(total)
                    .matches(found.matches()).rejected(found.rejected())
                    .status(matched > 0 ? "FOUND" : total > 0 ? "NONE_MATCHED" : "NO_LISTINGS")
                    .message(messageFor(found))
                    .build();
        } catch (AiException e) {
            log.warn("[{}] AI search failed for {}: {}", correlationId, what, e.getMessage());
            steps.add(step.outcome(outcomeOf(e)).resultCount(0)
                    .durationMs(System.currentTimeMillis() - start).detail(e.getMessage()).build());
            return answer.finishedAt(Instant.now()).status("PROVIDER_ERROR")
                    .retryable(e.getReason() == AiException.Reason.RATE_LIMITED
                            || e.getReason() == AiException.Reason.PROVIDER_ERROR)
                    .message(e.getMessage() + ". Nothing here says the product is not on sale.")
                    .build();
        }
    }

    private static String messageFor(AiProductSearchService.Found found) {
        if (!found.matches().isEmpty()) {
            return "Found by AI web search. Prices are what the AI read on each page, so open "
                    + "the page to check before relying on one.";
        }
        if (!found.rejected().isEmpty()) {
            return "The AI found listings, but none it could confirm as this product, on sale, "
                    + "with a price for this country.";
        }
        return found.productTitle() == null
                ? "The AI searched the web and could not tell which product this is. Adding a title "
                        + "or brand may help."
                : "The AI searched the web and found nobody selling this product in this country.";
    }

    private static String outcomeOf(AiException e) {
        return switch (e.getReason()) {
            case RATE_LIMITED -> "RATE_LIMITED";
            case AUTHENTICATION -> "AUTHENTICATION_ERROR";
            case NOT_CONFIGURED -> "SKIPPED";
            default -> "PROVIDER_ERROR";
        };
    }

    /** Every listing in one list, for callers that read {@code items}. */
    private static List<SearchResultItem> itemsOf(AiProductSearchService.Found found) {
        return Stream.concat(found.matches().stream(), found.rejected().stream())
                .map(l -> SearchResultItem.builder()
                        .marketplace(l.getMarketplace()).storefront(l.getStorefront())
                        .marketplaceItemId(l.getMarketplaceItemId())
                        .title(l.getTitle()).url(l.getUrl()).seller(l.getSeller())
                        .price(l.getPrice()).shipping(l.getShipping()).currency(l.getCurrency())
                        .priceEstimated(l.isPriceEstimated()).priceNote(l.getPriceNote())
                        .condition(l.getCondition()).availability(l.getAvailability())
                        .identifiers(l.getIdentifiers()).build())
                .toList();
    }

    private static boolean ebayOnly(ChannelSearchRequest request) {
        return request.getMarkets() != null && request.getMarkets().size() == 1
                && "EBAY".equalsIgnoreCase(String.valueOf(request.getMarkets().get(0)).trim());
    }

    private static int limitOf(ChannelSearchRequest request) {
        Integer asked = request.getMaxResults();
        return asked == null || asked < 1 ? DEFAULT_LIMIT : Math.min(asked, MAX_LIMIT);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    // ---------- inputs ----------

    /**
     * Collects identifiers from every source the caller gave, in order of
     * reliability: explicit values, then a pasted URL, then an image matched
     * against the catalogue.
     */
    private Map<String, String> resolveIdentifiers(ChannelSearchRequest request,
            List<SearchStep> steps) {
        Map<String, String> resolved = new LinkedHashMap<>();
        if (request.getIdentifiers() != null) {
            request.getIdentifiers().forEach((k, v) -> {
                if (k != null && v != null && !v.isBlank()) {
                    resolved.put(k.trim().toUpperCase(), v.trim());
                }
            });
        }

        if (request.getUrl() != null && !request.getUrl().isBlank()) {
            long start = System.currentTimeMillis();
            var parsed = MarketplaceUrlParser.parse(request.getUrl());
            steps.add(SearchStep.builder()
                    .marketplace(parsed.map(p -> p.marketplace().name()).orElse("—"))
                    .query(request.getUrl())
                    .identifierType("URL")
                    .outcome(parsed.isPresent() ? "SUCCESS" : "NO_RESULT")
                    .resultCount(parsed.isPresent() ? 1 : 0)
                    .durationMs(System.currentTimeMillis() - start)
                    .detail(parsed.map(p -> p.identifierType() + " " + p.itemId()
                                    + (p.countryCode() != null ? " (" + p.countryCode() + ")" : ""))
                            .orElse("No product identifier in that URL — a search or category "
                                    + "page has no single item to extract."))
                    .build());
            // An explicit identifier wins: the caller stated it, the URL was inferred.
            parsed.ifPresent(p -> resolved.putIfAbsent(p.identifierType(), p.itemId()));
        }

        if (resolved.isEmpty() && request.getImage() != null && !request.getImage().isBlank()) {
            // Stored under a reserved key rather than returned separately: it is
            // a query the image produced, and the attempt list is built from
            // this map. Stripped out before anything treats it as an identifier.
            String words = resolveFromImage(request.getImage(), resolved, steps);
            if (words != null && !words.isBlank()) {
                resolved.put(IMAGE_QUERY_KEY, words);
            }
        }
        return resolved;
    }

    /**
     * Matches an image against our own catalogue and borrows the identifiers of
     * whatever it finds.
     *
     * <p>Turns a photo into a product we already know, whose title is then
     * searched for, and only when nothing better was supplied.</p>
     */
    private String resolveFromImage(String image, Map<String, String> resolved,
            List<SearchStep> steps) {
        long start = System.currentTimeMillis();
        try {
            var matches = imageSearchService.searchByImage(image);
            steps.add(SearchStep.builder()
                    .marketplace("CATALOG")
                    .identifierType("IMAGE")
                    .outcome(matches.isEmpty() ? "NO_RESULT" : "SUCCESS")
                    .resultCount(matches.size())
                    .durationMs(System.currentTimeMillis() - start)
                    .detail(matches.isEmpty()
                            ? "No catalogue product matched that image"
                            : "Matched " + matches.get(0).getTitle()
                                    + " (" + matches.get(0).getSimilarityPct() + "% similar)")
                    .build());
            if (!matches.isEmpty()) {
                return matches.get(0).getTitle();
            }
        } catch (RuntimeException e) {
            steps.add(SearchStep.builder()
                    .marketplace("CATALOG").identifierType("IMAGE")
                    .outcome("PROVIDER_ERROR").resultCount(0)
                    .durationMs(System.currentTimeMillis() - start)
                    .detail(e.getMessage()).build());
        }
        return describeImage(image, steps);
    }

    /**
     * Asks a model what the photograph shows, when our own catalogue does not
     * recognise it.
     *
     * <p>Second, not first: a catalogue match is an exact hit on a product we
     * already track, while a description is a guess that may fit thousands of
     * listings. The words become the search — the model
     * supplies no price and no identifier, only what to search for.</p>
     */
    private String describeImage(String image, List<SearchStep> steps) {
        if (!imageDescriptionService.isAvailable()) {
            return null;
        }
        long start = System.currentTimeMillis();
        String words = imageDescriptionService.describe(image);
        steps.add(SearchStep.builder()
                .marketplace("AI")
                .identifierType("IMAGE")
                .outcome(words.isBlank() ? "NO_RESULT" : "SUCCESS")
                .resultCount(words.isBlank() ? 0 : 1)
                .durationMs(System.currentTimeMillis() - start)
                .detail(words.isBlank()
                        ? "The model could not describe that image"
                        : "Described as \"" + words + "\"")
                .build());
        return words.isBlank() ? null : words;
    }
}
