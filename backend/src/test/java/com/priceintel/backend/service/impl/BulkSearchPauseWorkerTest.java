package com.priceintel.backend.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.dto.response.ChannelSearchResponse;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;

/** The worker honouring a pause or stop between rows. */
class BulkSearchPauseWorkerTest {

    private final BulkSearchJobRepository jobRepo = mock(BulkSearchJobRepository.class);
    private final BulkSearchRowRepository rowRepo = mock(BulkSearchRowRepository.class);
    private final ChannelSearchPlanner planner = mock(ChannelSearchPlanner.class);
    private final AsyncBulkSearchProcessor worker =
            new AsyncBulkSearchProcessor(jobRepo, rowRepo, planner, new ObjectMapper());

    private BulkSearchJob job;
    private List<BulkSearchRow> rows;

    @BeforeEach
    void setUp() {
        job = BulkSearchJob.builder().status(BulkSearchJob.Status.PENDING).totalRows(4).build();
        job.setId(7L);
        rows = List.of(row(1), row(2), row(3), row(4));
        when(jobRepo.findById(7L)).thenReturn(Optional.of(job));
        when(rowRepo.findByJobIdOrderByRowNumberAsc(7L)).thenReturn(rows);
    }

    private BulkSearchRow row(int n) {
        return BulkSearchRow.builder().rowNumber(n).inputTitle("Item " + n)
                .status(BulkSearchRow.Status.PENDING).build();
    }

    /** Each search succeeds; the given action is requested during the second. */
    private void requestDuringSecondRow(BulkSearchJob.Action action) {
        int[] calls = {0};
        when(planner.search(any())).thenAnswer(a -> {
            if (++calls[0] == 2) {
                worker.request(7L, action);
            }
            return ChannelSearchResponse.builder().status("FOUND").build();
        });
    }

    @Test
    @DisplayName("pause: the row in hand finishes, the rest wait, and the run is not finished")
    void pausesBetweenRows() {
        requestDuringSecondRow(BulkSearchJob.Action.PAUSE);

        worker.run(7L);

        verify(planner, times(2)).search(any());
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.PAUSED);
        assertThat(job.getProcessedRows()).isEqualTo(2);
        assertThat(job.getFinishedAt()).isNull();
        assertThat(job.getMessage()).contains("Paused after 2 of 4").contains("remaining 2");
        assertThat(rows.get(2).getStatus()).isEqualTo(BulkSearchRow.Status.PENDING);
        assertThat(worker.pendingRequest(7L)).isNull();
    }

    @Test
    @DisplayName("resume: a paused run carries on without searching any row twice")
    void resumeSkipsSearchedRows() {
        requestDuringSecondRow(BulkSearchJob.Action.PAUSE);
        worker.run(7L);
        job.setStatus(BulkSearchJob.Status.PENDING);

        worker.run(7L);

        verify(planner, times(4)).search(any());
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.COMPLETED);
        assertThat(job.getProcessedRows()).isEqualTo(4);
        assertThat(job.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("stop: results are kept, the rest are left unsearched, and the run is finished")
    void stopsBetweenRows() {
        requestDuringSecondRow(BulkSearchJob.Action.STOP);

        worker.run(7L);

        verify(planner, times(2)).search(any());
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.STOPPED);
        assertThat(job.getFoundRows()).isEqualTo(2);
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(job.getMessage()).contains("Stopped after 2 of 4").contains("2 not searched");
    }

    @Test
    @DisplayName("a run paused while queued does not start")
    void pausedInQueueDoesNotStart() {
        job.setStatus(BulkSearchJob.Status.PAUSED);
        worker.request(7L, BulkSearchJob.Action.PAUSE);

        worker.run(7L);

        verify(planner, never()).search(any());
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.PAUSED);
        assertThat(worker.pendingRequest(7L)).isNull();
    }

    @Test
    @DisplayName("a pause asked for after the last row lets the run complete")
    void lateRequestIsDropped() {
        when(planner.search(any())).thenReturn(ChannelSearchResponse.builder().status("FOUND").build());

        worker.run(7L);
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.COMPLETED);
        assertThat(worker.pendingRequest(7L)).isNull();
    }
}
