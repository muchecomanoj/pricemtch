package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.ai.AiGateway;
import com.priceintel.backend.ai.OpenAiProperties;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.marketplace.Marketplace;
import com.priceintel.backend.marketplace.model.SearchResult;
import com.priceintel.backend.marketplace.model.SearchResultItem;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;
import com.priceintel.backend.service.MarketplaceService;

/**
 * Bulk rows that give an ASIN and nothing else are settled by Amazon alone.
 *
 * <p>In a 303-row UK run, eBay and the AI review took 6.5 of 8.4 minutes. eBay
 * found nothing for 299 rows, and the AI passed an unrelated eBay listing as the
 * product for two others, having only that listing's own title to compare with.</p>
 */
class AsinOnlyRowTest {

    private static final String ASIN = "B0058O8PUU";

    private final MarketplaceService marketplaces = mock(MarketplaceService.class);
    private final MarketplaceItemService tracked = mock(MarketplaceItemService.class);
    private final AiGateway ai = mock(AiGateway.class);
    private final BulkSearchJobRepository jobs = mock(BulkSearchJobRepository.class);
    private final BulkSearchRowRepository rows = mock(BulkSearchRowRepository.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private AsyncBulkSearchProcessor worker;

    @BeforeEach
    void setUp() {
        var planner = new ChannelSearchPlanner(marketplaces, mock(ProductImageSearchService.class),
                mock(ImageDescriptionService.class),
                new ListingJudgeService(ai, mapper, new OpenAiProperties()), tracked);
        worker = new AsyncBulkSearchProcessor(jobs, rows, planner, mapper);
        when(marketplaces.search(any(), any())).thenReturn(listings());
        when(tracked.record(any())).thenReturn(new MarketplaceItemService.Recorded(0, 0, 0));
    }

    private static SearchResult listings(String... asins) {
        List<SearchResultItem> items = new ArrayList<>();
        for (String a : asins) {
            items.add(SearchResultItem.builder().marketplaceItemId(a).title("Listing " + a)
                    .price(new BigDecimal("271.00")).currency("GBP").build());
        }
        return SearchResult.builder().items(items).totalResults(items.size()).build();
    }

    private BulkSearchRow run(BulkSearchRow row) {
        BulkSearchJob job = BulkSearchJob.builder().region("GB").judge(true).totalRows(1)
                .status(BulkSearchJob.Status.PENDING).build();
        job.setId(1L);
        row.setStatus(BulkSearchRow.Status.PENDING);
        when(jobs.findById(1L)).thenReturn(Optional.of(job));
        when(rows.findByJobIdOrderByRowNumberAsc(1L)).thenReturn(List.of(row));
        worker.run(1L);
        return row;
    }

    @Test
    @DisplayName("the ASIN's own page is a match, without eBay or the AI")
    void settledByAmazon() {
        when(marketplaces.search(eq(Marketplace.AMAZON), any())).thenReturn(listings(ASIN));

        BulkSearchRow row = run(BulkSearchRow.builder().inputAsin(ASIN).build());

        assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.FOUND);
        assertThat(row.getMatchCount()).isEqualTo(1);
        assertThat(row.getMatchesJson()).contains(ASIN, "ASIN_LOOKUP", "271.00");
        verify(marketplaces, never()).search(eq(Marketplace.EBAY), any());
        verifyNoInteractions(ai);
        verify(tracked).record(any());
    }

    @Test
    @DisplayName("not on Amazon means nothing matched, whatever eBay would have said")
    void noUnrelatedEbayMatch() {
        when(marketplaces.search(eq(Marketplace.EBAY), any())).thenReturn(listings("v1|1|0"));

        BulkSearchRow row = run(BulkSearchRow.builder().inputAsin(ASIN).build());

        assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.NO_LISTINGS);
        assertThat(row.getMatchCount()).isZero();
    }

    @Test
    @DisplayName("a different ASIN coming back is not waved through")
    void anotherAsinIsNotConfirmed() {
        when(marketplaces.search(eq(Marketplace.AMAZON), any())).thenReturn(listings("B07F4B2YW6"));

        BulkSearchRow row = run(BulkSearchRow.builder().inputAsin(ASIN).build());

        assertThat(row.getStatus()).isNotEqualTo(BulkSearchRow.Status.FOUND);
    }

    @Test
    @DisplayName("a row with a title still gets eBay, and is not confirmed by ASIN alone")
    void titledRowIsCheckedInFull() {
        when(marketplaces.search(eq(Marketplace.AMAZON), any())).thenReturn(listings(ASIN));

        BulkSearchRow row = run(BulkSearchRow.builder().inputAsin(ASIN)
                .inputTitle("Chair mat, single").build());

        verify(marketplaces).search(eq(Marketplace.EBAY), any());
        assertThat(String.valueOf(row.getMatchesJson())).doesNotContain("ASIN_LOOKUP");
    }
}
