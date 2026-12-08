package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.dto.request.ChannelSearchRequest;
import com.priceintel.backend.dto.request.MarketplaceSearchRequest;
import com.priceintel.backend.dto.response.ChannelSearchResponse;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.marketplace.Marketplace;
import com.priceintel.backend.marketplace.MarketplaceAdapter;
import com.priceintel.backend.marketplace.MarketplaceAdapterFactory;
import com.priceintel.backend.marketplace.model.SearchResult;
import com.priceintel.backend.marketplace.model.SearchResultItem;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;
import com.priceintel.backend.service.MarketplaceService;

/**
 * Why a search came back empty.
 *
 * <p>A UK bulk run of 231 ASINs reported 56 as "Searched every channel and found
 * nothing. Check the identifier is correct". In 54 of them Amazon UK had the
 * product but showed no price, so the listing was hidden; one more was never
 * searched because the Amazon reader failed. Both read as "wrong identifier",
 * and the one that needed a retry was counted as a result.</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EmptySearchReasonTest {

    private static final String ASIN = "B001ZS9VCY";

    @Mock MarketplaceService marketplaceService;
    @Mock ProductImageSearchService imageSearchService;
    @Mock ImageDescriptionService imageDescriptionService;
    @Mock ListingJudgeService judgeService;
    @Mock MarketplaceItemService marketplaceItems;

    private ChannelSearchPlanner planner;

    @BeforeEach
    void setUp() {
        planner = new ChannelSearchPlanner(marketplaceService, imageSearchService,
                imageDescriptionService, judgeService, marketplaceItems);
        // eBay does not index ASINs: it answers, with nothing.
        when(marketplaceService.search(eq(Marketplace.EBAY), any())).thenReturn(empty().build());
    }

    private static SearchResult.SearchResultBuilder empty() {
        return SearchResult.builder().items(new ArrayList<>()).totalResults(0)
                .sourceTimestamp(LocalDateTime.now());
    }

    private ChannelSearchResponse searchUk() {
        return planner.search(ChannelSearchRequest.builder()
                .identifiers(Map.of("ASIN", ASIN)).region("GB").judge(true).build());
    }

    @Nested
    @DisplayName("the planner's answer")
    class Planner {

        @Test
        @DisplayName("found on Amazon but unpriced says so, not 'check the identifier'")
        void unpricedIsNamed() {
            when(marketplaceService.search(eq(Marketplace.AMAZON), any()))
                    .thenReturn(empty().hiddenUnpriced(1).build());

            ChannelSearchResponse r = searchUk();

            assertThat(r.getStatus()).isEqualTo("NO_LISTINGS");
            assertThat(r.getMessage()).startsWith("Found on Amazon, but the listing has no price")
                    .doesNotContain("Check the identifier");
            assertThat(r.isRetryable()).isFalse();
            assertThat(r.getSteps()).anyMatch(s -> "AMAZON".equals(s.getMarketplace())
                    && "UNPRICED".equals(s.getOutcome()));
        }

        @Test
        @DisplayName("an Amazon reader that failed is 'could not search', and retryable")
        void readerFailureIsNotAResult() {
            when(marketplaceService.search(eq(Marketplace.AMAZON), any()))
                    .thenReturn(empty().incomplete(true).build());

            ChannelSearchResponse r = searchUk();

            assertThat(r.getMessage()).startsWith("Could not search Amazon");
            assertThat(r.isRetryable()).isTrue();
        }

        @Test
        @DisplayName("an Amazon call that threw is 'could not search', and retryable")
        void thrownErrorIsNotAResult() {
            // Row 102: the reader's reply could not even be parsed.
            when(marketplaceService.search(eq(Marketplace.AMAZON), any()))
                    .thenThrow(new IllegalStateException("Error while extracting response"));

            ChannelSearchResponse r = searchUk();

            assertThat(r.getMessage()).startsWith("Could not search Amazon");
            assertThat(r.isRetryable()).isTrue();
        }

        @Test
        @DisplayName("truly nothing anywhere keeps the old wording")
        void nothingAnywhere() {
            when(marketplaceService.search(eq(Marketplace.AMAZON), any()))
                    .thenReturn(empty().build());

            ChannelSearchResponse r = searchUk();

            assertThat(r.getMessage()).startsWith("Searched every channel and found nothing");
            assertThat(r.isRetryable()).isFalse();
        }
    }

    @Nested
    @DisplayName("hiding unpriced listings")
    class Hiding {

        @Test
        @DisplayName("counts what it hid, so the empty answer can explain itself")
        void hiddenAreCounted() {
            MarketplaceAdapterFactory factory = mock(MarketplaceAdapterFactory.class);
            MarketplaceAdapter adapter = mock(MarketplaceAdapter.class);
            when(factory.getAdapter(Marketplace.AMAZON)).thenReturn(adapter);
            when(adapter.search(any())).thenReturn(empty().items(new ArrayList<>(List.of(
                    SearchResultItem.builder().title("unpriced").build(),
                    SearchResultItem.builder().title("priced").price(new BigDecimal("9.99")).build())))
                    .totalResults(2).build());

            SearchResult r = new MarketplaceServiceImpl(factory).search(Marketplace.AMAZON,
                    MarketplaceSearchRequest.builder().query(ASIN).build());

            assertThat(r.getItems()).hasSize(1);
            assertThat(r.getHiddenUnpriced()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("the bulk row")
    class BulkRow {

        @Mock ChannelSearchPlanner mockPlanner;
        @Mock BulkSearchJobRepository jobRepo;
        @Mock BulkSearchRowRepository rowRepo;

        private BulkSearchRow runRowWith(ChannelSearchResponse answer) {
            BulkSearchJob job = BulkSearchJob.builder()
                    .tenantId(7L).region("GB").judge(true).totalRows(1).build();
            job.setId(11L);
            BulkSearchRow row = BulkSearchRow.builder()
                    .jobId(11L).rowNumber(102).inputAsin("B0D6YWRXCV")
                    .status(BulkSearchRow.Status.PENDING).build();
            row.setId(1L);
            when(jobRepo.findById(11L)).thenReturn(Optional.of(job));
            when(rowRepo.findByJobIdOrderByRowNumberAsc(11L)).thenReturn(List.of(row));
            when(mockPlanner.search(any())).thenReturn(answer);

            new AsyncBulkSearchProcessor(jobRepo, rowRepo, mockPlanner, new ObjectMapper())
                    .run(11L);

            ArgumentCaptor<BulkSearchRow> saved = ArgumentCaptor.forClass(BulkSearchRow.class);
            org.mockito.Mockito.verify(rowRepo, org.mockito.Mockito.atLeastOnce())
                    .save(saved.capture());
            return saved.getValue();
        }

        @Test
        @DisplayName("a channel that could not be searched is 'not searched', not 'nothing matched'")
        void retryableEmptyIsAnError() {
            BulkSearchRow row = runRowWith(ChannelSearchResponse.builder()
                    .status("NO_LISTINGS").items(List.of()).retryable(true)
                    .message("Could not search Amazon").build());

            assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.ERROR);
            assertThat(row.getMessage()).isEqualTo("Could not search Amazon");
        }

        @Test
        @DisplayName("found-but-unpriced stays 'nothing matched'")
        void unpricedStaysNoListings() {
            BulkSearchRow row = runRowWith(ChannelSearchResponse.builder()
                    .status("NO_LISTINGS").items(List.of()).retryable(false).build());

            assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.NO_LISTINGS);
        }

        @Test
        @DisplayName("a listing the AI could not check stays 'not judged' — it was found")
        void unjudgedListingIsNotAnError() {
            BulkSearchRow row = runRowWith(ChannelSearchResponse.builder()
                    .status("NOT_JUDGED").items(List.of(SearchResultItem.builder().build()))
                    .retryable(true).build());

            assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.NOT_JUDGED);
        }
    }
}
