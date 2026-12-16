package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.ai.OpenAiProperties;
import com.priceintel.backend.ai.OpenAiWebSearchClient;
import com.priceintel.backend.ai.OpenAiWebSearchClient.Answer;
import com.priceintel.backend.ai.OpenAiWebSearchClient.Question;
import com.priceintel.backend.dto.request.ChannelSearchRequest;
import com.priceintel.backend.dto.response.ChannelSearchResponse;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.exception.AiException;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;

/** What single and bulk search accept from the AI web search, and what they do not. */
class AiProductSearchTest {

    private static final String SHOP = "https://shop.example.co.uk/p/widget";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final OpenAiWebSearchClient client = mock(OpenAiWebSearchClient.class);
    private final ChannelSearchPlanner planner = new ChannelSearchPlanner(
            mock(ProductImageSearchService.class), mock(ImageDescriptionService.class),
            new AiProductSearchService(client, mapper));

    private static String offer(String url, String price, String currency, String match,
            String page, String availability, String condition) {
        return """
                {"shop":"Shop","title":"Widget","url":"%s","price":%s,"currency":"%s","shipping":null,
                 "condition":"%s","availability":"%s","page":"%s","match":"%s","reason":"Model number agrees."}
                """.formatted(url, price, currency, condition, availability, page, match);
    }

    private static String good(String url, String price) {
        return offer(url, price, "GBP", "SAME", "PRODUCT", "IN_STOCK", "NEW");
    }

    private static Answer answer(Set<String> sources, String... offers) {
        return new Answer("{\"product_title\":\"Widget\",\"offers\":[" + String.join(",", offers) + "]}",
                sources, 3, 100, 50);
    }

    private ChannelSearchResponse searchUk() {
        return planner.search(ChannelSearchRequest.builder()
                .identifiers(Map.of("ASIN", "B000000001")).region("GB").judge(true).build());
    }

    private ChannelSearchResponse searchUkFor(String offer) {
        when(client.ask(any())).thenReturn(answer(Set.of(SHOP), offer));
        return searchUk();
    }

    @Test
    @DisplayName("an offer for the product, on its own page, in pounds, is a match")
    void match() {
        ChannelSearchResponse r = searchUkFor(good(SHOP, "12.5"));

        assertThat(r.getStatus()).isEqualTo("FOUND");
        var l = r.getMatches().get(0);
        assertThat(l.getPrice()).isEqualByComparingTo("12.50");
        assertThat(l.getMarketplace()).isEqualTo("WEB");
        assertThat(l.getSeller()).isEqualTo("Shop");
        assertThat(l.getStorefront()).isEqualTo("GB");
        assertThat(l.getDecision()).isEqualTo("MATCH");
        assertThat(l.getIdentifiers()).anyMatch(i -> "B000000001".equals(i.getValue()));
    }

    @Test
    @DisplayName("the question names the product, the country and the currency")
    void question() {
        searchUkFor(good(SHOP, "12.5"));

        ArgumentCaptor<Question> q = ArgumentCaptor.forClass(Question.class);
        verify(client).ask(q.capture());
        assertThat(q.getValue().input()).contains("ASIN: B000000001", "for United Kingdom");
        assertThat(q.getValue().instructions()).contains("GBP");
        assertThat(q.getValue().country()).isEqualTo("GB");
    }

    @Test
    @DisplayName("a page the search never returned is dropped, whatever price it claims")
    void inventedPage() {
        ChannelSearchResponse r = searchUkFor(good("https://www.amazon.co.uk/dp/B000000001", "9.99"));

        assertThat(r.getStatus()).isEqualTo("NO_LISTINGS");
        assertThat(r.getItems()).isEmpty();
    }

    @Test
    @DisplayName("the same page with a tracking tag or www still counts as returned")
    void samePageDifferentlyWritten() {
        ChannelSearchResponse r = searchUkFor(
                good("https://www.shop.example.co.uk/p/widget/?utm_source=openai", "9.99"));

        assertThat(r.getStatus()).isEqualTo("FOUND");
        assertThat(r.getMatches().get(0).getUrl()).doesNotContain("utm_source");
    }

    @Test
    @DisplayName("dollars are not a UK price")
    void otherCurrency() {
        ChannelSearchResponse r = searchUkFor(
                offer(SHOP, "12.5", "USD", "SAME", "PRODUCT", "IN_STOCK", "NEW"));

        assertThat(r.getStatus()).isEqualTo("NONE_MATCHED");
        assertThat(r.getRejected().get(0).getReason()).contains("USD", "GBP");
    }

    @Test
    @DisplayName("ended, out of stock, unpriced, list-page and different products are not matches")
    void notForSale() {
        for (String bad : List.of(
                offer(SHOP, "5", "GBP", "SAME", "PRODUCT", "ENDED", "NEW"),
                offer(SHOP, "5", "GBP", "SAME", "PRODUCT", "OUT_OF_STOCK", "NEW"),
                offer(SHOP, "null", "GBP", "SAME", "PRODUCT", "IN_STOCK", "NEW"),
                offer(SHOP, "5", "GBP", "SAME", "LIST", "IN_STOCK", "NEW"),
                offer(SHOP, "5", "GBP", "VARIANT", "PRODUCT", "IN_STOCK", "NEW"))) {
            when(client.ask(any())).thenReturn(answer(Set.of(SHOP), bad));
            ChannelSearchResponse r = planner.search(ChannelSearchRequest.builder()
                    .identifiers(Map.of("ASIN", "B000000001")).region("GB").forceRefresh(true).build());
            assertThat(r.getStatus()).as(bad).isEqualTo("NONE_MATCHED");
            assertThat(r.getRejected().get(0).getReason()).isNotBlank();
        }
    }

    @Test
    @DisplayName("Amazon's price quoted by a comparison site counts, marked as an estimate, after direct prices")
    void quoted() {
        String site = "https://www.compare.example.co.uk/widget";
        String amazon = offer(site, "4", "GBP", "SAME", "QUOTE", "IN_STOCK", "NEW")
                .replace("\"shop\":\"Shop\"", "\"shop\":\"Amazon\"");
        String other = offer(site, "6", "GBP", "SAME", "QUOTE", "IN_STOCK", "NEW");
        when(client.ask(any())).thenReturn(answer(Set.of(SHOP, site), amazon, other, good(SHOP, "5")));

        var matches = searchUk().getMatches();

        assertThat(matches).extracting(l -> l.getSeller()).containsExactly("Shop",
                "Amazon (quoted by compare.example.co.uk)", "Shop (quoted by compare.example.co.uk)");
        assertThat(matches.get(0).isPriceEstimated()).isFalse();
        assertThat(matches.get(1).isPriceEstimated()).isTrue();
        assertThat(matches.get(1).getPriceNote()).contains("may be out of date");
        assertThat(matches.get(1).getMarketplace()).isEqualTo("WEB");
    }

    @Test
    @DisplayName("eBay's price on eBay's own comparison page is not a quote")
    void ownComparisonPage() {
        String url = "https://www.ebay.co.uk/p/20041925093";
        when(client.ask(any())).thenReturn(answer(Set.of(url),
                offer(url, "5", "GBP", "SAME", "QUOTE", "IN_STOCK", "NEW")
                        .replace("\"shop\":\"Shop\"", "\"shop\":\"eBay UK\"")));

        var l = searchUk().getMatches().get(0);

        assertThat(l.getSeller()).isEqualTo("eBay UK");
        assertThat(l.isPriceEstimated()).isFalse();
    }

    @Test
    @DisplayName("a close alternative is shown as similar, never as a match")
    void similar() {
        ChannelSearchResponse r = searchUkFor(
                offer(SHOP, "5", "GBP", "VARIANT", "PRODUCT", "IN_STOCK", "NEW"));

        assertThat(r.getMatches()).isEmpty();
        assertThat(r.getRejected().get(0).getDecision()).isEqualTo("SIMILAR");
    }

    @Test
    @DisplayName("the right product with an unusable price is not called a different product")
    void unusableIsNotDifferent() {
        assertThat(searchUkFor(offer(SHOP, "5", "EUR", "SAME", "PRODUCT", "IN_STOCK", "NEW"))
                .getRejected().get(0).getDecision()).isEqualTo("NOT_USABLE");
    }

    @Test
    @DisplayName("a used one is the same product, not a like-for-like price")
    void used() {
        ChannelSearchResponse r = searchUkFor(
                offer(SHOP, "5", "GBP", "SAME", "PRODUCT", "IN_STOCK", "USED"));

        assertThat(r.getMatches().get(0).getDecision()).isEqualTo("EQUIVALENT");
    }

    @Test
    @DisplayName("an eBay page keeps its item number")
    void ebay() {
        String url = "https://www.ebay.co.uk/itm/235851041808";
        when(client.ask(any())).thenReturn(answer(Set.of(url), good(url, "20")));

        var l = searchUk().getMatches().get(0);

        assertThat(l.getMarketplace()).isEqualTo("EBAY");
        assertThat(l.getMarketplaceItemId()).isEqualTo("235851041808");
    }

    @Test
    @DisplayName("a failed search is 'could not look', not 'nothing found', and is not remembered")
    void failure() {
        when(client.ask(any())).thenThrow(new AiException("The AI search did not answer in time"))
                .thenReturn(answer(Set.of(SHOP), good(SHOP, "5")));

        ChannelSearchResponse r = searchUk();

        assertThat(r.getStatus()).isEqualTo("PROVIDER_ERROR");
        assertThat(r.isRetryable()).isTrue();
        assertThat(searchUk().getStatus()).isEqualTo("FOUND");
    }

    @Test
    @DisplayName("asking again is free, unless a refresh is asked for")
    void reused() {
        searchUkFor(good(SHOP, "5"));
        ChannelSearchResponse again = searchUk();
        assertThat(again.getSteps().get(0).isFromCache()).isTrue();
        verify(client, times(1)).ask(any());

        planner.search(ChannelSearchRequest.builder()
                .identifiers(Map.of("ASIN", "B000000001")).region("GB").forceRefresh(true).build());
        verify(client, times(2)).ask(any());
    }

    @Test
    @DisplayName("bulk: rows run side by side, none twice, and a repeated product is searched once")
    void bulk() {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        when(client.ask(any())).thenAnswer(a -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            Thread.sleep(100);
            now.decrementAndGet();
            return answer(Set.of(SHOP), good(SHOP, "5"));
        });
        BulkSearchJobRepository jobs = mock(BulkSearchJobRepository.class);
        BulkSearchRowRepository rows = mock(BulkSearchRowRepository.class);
        BulkSearchJob job = BulkSearchJob.builder().region("GB").totalRows(12)
                .status(BulkSearchJob.Status.PENDING).build();
        job.setId(1L);
        List<BulkSearchRow> file = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            // Two rows for each of six products.
            file.add(BulkSearchRow.builder().rowNumber(i + 2).inputAsin("B00000000" + i / 2)
                    .status(BulkSearchRow.Status.PENDING).build());
        }
        when(jobs.findById(1L)).thenReturn(Optional.of(job));
        when(rows.findByJobIdOrderByRowNumberAsc(1L)).thenReturn(file);
        OpenAiProperties props = new OpenAiProperties();
        props.setProductSearchConcurrency(4);
        AsyncBulkSearchProcessor worker = new AsyncBulkSearchProcessor(jobs, rows, planner, mapper);
        worker.setRowsAtOnce(props);

        worker.run(1L);

        assertThat(file).allMatch(r -> r.getStatus() == BulkSearchRow.Status.FOUND);
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.COMPLETED);
        assertThat(job.getFoundRows()).isEqualTo(12);
        assertThat(most.get()).isBetween(2, 4);
        verify(client, times(6)).ask(any());
    }
}
