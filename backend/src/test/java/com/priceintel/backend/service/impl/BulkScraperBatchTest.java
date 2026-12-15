package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.marketplace.scraper.AmazonScraperSearch;
import com.priceintel.backend.marketplace.scraper.ScraperBulkPrefetcher;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;

/** Which rows a bulk run hands to the scraper's bulk API, and when. */
class BulkScraperBatchTest {

    private final ScraperBulkPrefetcher prefetcher = mock(ScraperBulkPrefetcher.class);
    private final AmazonScraperSearch scraperSearch = mock(AmazonScraperSearch.class);
    private final AsyncBulkSearchProcessor worker = new AsyncBulkSearchProcessor(
            mock(BulkSearchJobRepository.class), mock(BulkSearchRowRepository.class),
            mock(ChannelSearchPlanner.class), new ObjectMapper());

    private final BulkSearchJob job = BulkSearchJob.builder().region("GB").build();

    @BeforeEach
    void setUp() {
        worker.setScraperBatching(prefetcher, scraperSearch);
        when(prefetcher.applies()).thenReturn(true);
        when(scraperSearch.handlesStorefront(anyString())).thenAnswer(
                a -> List.of("GB", "DE", "IN").contains(a.getArgument(0, String.class)));
    }

    private BulkSearchRow row(String asin, String region, BulkSearchRow.Status status) {
        return BulkSearchRow.builder().inputAsin(asin).inputRegion(region).status(status).build();
    }

    @Test
    @DisplayName("pending ASIN rows are read together, one batch per storefront")
    void groupsByStorefront() {
        worker.prefetchBatch(job, List.of(
                row("B000000001", null, BulkSearchRow.Status.PENDING),
                row(" B000000002 ", null, BulkSearchRow.Status.PENDING),
                row("B000000003", "DE", BulkSearchRow.Status.PENDING)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> gb = ArgumentCaptor.forClass(Collection.class);
        verify(prefetcher).prefetch(gb.capture(), eq("GB"));
        assertThat(gb.getValue()).containsExactly("B000000001", "B000000002");
        verify(prefetcher).prefetch(List.of("B000000003"), "DE");
    }

    @Test
    @DisplayName("rows already searched, rows without an ASIN and SP-API storefronts are left out")
    void skipsWhatItCannotHelp() {
        worker.prefetchBatch(job, List.of(
                row("B000000001", null, BulkSearchRow.Status.FOUND),
                row(null, null, BulkSearchRow.Status.PENDING),
                row("B000000003", "US", BulkSearchRow.Status.PENDING)));

        verify(prefetcher, never()).prefetch(anyCollection(), any());
    }

    @Test
    @DisplayName("with the Flask scraper, nothing is read in bulk")
    void notWhenItDoesNotApply() {
        when(prefetcher.applies()).thenReturn(false);

        worker.prefetchBatch(job, new ArrayList<>(List.of(
                row("B000000001", null, BulkSearchRow.Status.PENDING))));

        verify(prefetcher, never()).prefetch(anyCollection(), any());
    }

    @Test
    @DisplayName("a failing batch does not stop the run")
    void failureIsContained() {
        when(prefetcher.prefetch(anyCollection(), any())).thenThrow(new RuntimeException("down"));

        worker.prefetchBatch(job, List.of(row("B000000001", null, BulkSearchRow.Status.PENDING)));
        // Reaching here is the assertion: the exception was contained.
    }
}
