package com.priceintel.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchJob.Action;
import com.priceintel.backend.entity.BulkSearchJob.Status;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.exception.BadRequestException;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;
import com.priceintel.backend.security.TenantContext;
import com.priceintel.backend.service.impl.AsyncBulkSearchProcessor;
import com.priceintel.backend.service.impl.BulkSearchService;

/** Pausing, resuming and stopping a bulk run from the screen. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BulkSearchPauseTest {

    @Mock BulkSearchJobRepository jobRepo;
    @Mock BulkSearchRowRepository rowRepo;
    @Mock AsyncBulkSearchProcessor processor;

    @InjectMocks BulkSearchService service;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private BulkSearchJob job(Status status) {
        BulkSearchJob job = BulkSearchJob.builder().tenantId(1L).status(status)
                .totalRows(231).processedRows(80).foundRows(30).emptyRows(50).build();
        when(jobRepo.findById(5L)).thenReturn(Optional.of(job));
        TenantContext.set(1L, false);
        return job;
    }

    @Test
    @DisplayName("pausing a running search asks the worker and leaves the job untouched")
    void pauseRunning() {
        BulkSearchJob job = job(Status.PROCESSING);

        BulkSearchJob out = service.pause(5L);

        verify(processor).request(5L, Action.PAUSE);
        verify(jobRepo, never()).save(any());
        assertThat(out.getStatus()).isEqualTo(Status.PROCESSING);
        assertThat(out.getPendingAction()).isEqualTo(Action.PAUSE);
        assertThat(job.getMessage()).startsWith("Pausing");
    }

    @Test
    @DisplayName("pausing a queued search pauses it at once")
    void pauseQueued() {
        BulkSearchJob job = job(Status.PENDING);

        service.pause(5L);

        assertThat(job.getStatus()).isEqualTo(Status.PAUSED);
        verify(jobRepo).save(job);
    }

    @Test
    @DisplayName("a finished search cannot be paused")
    void pauseFinished() {
        job(Status.COMPLETED);

        assertThatThrownBy(() -> service.pause(5L))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("already finished");
        verify(processor, never()).request(any(), any());
    }

    @Test
    @DisplayName("resuming a paused search queues it again from where it stopped")
    void resumePaused() {
        BulkSearchJob job = job(Status.PAUSED);

        service.resume(5L);

        assertThat(job.getStatus()).isEqualTo(Status.PENDING);
        assertThat(job.getMessage()).contains("151 row(s) left");
        verify(processor).clearRequest(5L);
        verify(processor).run(5L);
    }

    @Test
    @DisplayName("resuming before the pause took effect cancels the pause")
    void resumeCancelsPendingPause() {
        job(Status.PROCESSING);
        when(processor.pendingRequest(5L)).thenReturn(Action.PAUSE);

        BulkSearchJob out = service.resume(5L);

        verify(processor).clearRequest(5L);
        verify(processor, never()).run(any());
        assertThat(out.getPendingAction()).isNull();
    }

    @Test
    @DisplayName("only a paused search can be resumed")
    void resumeNotPaused() {
        job(Status.COMPLETED);

        assertThatThrownBy(() -> service.resume(5L)).isInstanceOf(BadRequestException.class);
        verify(processor, never()).run(any());
    }

    @Test
    @DisplayName("stopping a paused search finishes it at once, keeping its results")
    void stopPaused() {
        BulkSearchJob job = job(Status.PAUSED);

        service.stop(5L);

        assertThat(job.getStatus()).isEqualTo(Status.STOPPED);
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(job.getFoundRows()).isEqualTo(30);
        assertThat(job.getMessage()).contains("151 not searched");
        verify(jobRepo).save(job);
    }

    @Test
    @DisplayName("stopping a running search asks the worker")
    void stopRunning() {
        job(Status.PROCESSING);

        BulkSearchJob out = service.stop(5L);

        verify(processor).request(5L, Action.STOP);
        assertThat(out.getPendingAction()).isEqualTo(Action.STOP);
        verify(jobRepo, never()).save(any());
    }

    @Test
    @DisplayName("a stopped search can be deleted")
    void deleteStopped() {
        BulkSearchJob job = job(Status.STOPPED);
        job.setFinishedAt(LocalDateTime.now());

        service.delete(5L);

        verify(jobRepo).delete(job);
    }

    @Test
    @DisplayName("retry on a stopped search also searches the rows it never reached")
    void retryStoppedIncludesUnsearched() {
        BulkSearchJob job = job(Status.STOPPED);
        BulkSearchRow pending = BulkSearchRow.builder().status(BulkSearchRow.Status.PENDING).build();
        when(rowRepo.findByJobIdAndStatus(5L, BulkSearchRow.Status.ERROR)).thenReturn(List.of());
        when(rowRepo.findByJobIdAndStatus(5L, BulkSearchRow.Status.PENDING)).thenReturn(List.of(pending));

        service.retryFailedRows(5L);

        assertThat(job.getStatus()).isEqualTo(Status.PENDING);
        assertThat(job.getProcessedRows()).isEqualTo(80);
        verify(processor).run(5L);
    }

    @Test
    @DisplayName("retry is refused on a paused search")
    void retryPaused() {
        job(Status.PAUSED);

        assertThatThrownBy(() -> service.retryFailedRows(5L))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("Resume");
    }
}
