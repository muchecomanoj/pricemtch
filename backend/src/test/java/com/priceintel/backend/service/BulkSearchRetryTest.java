package com.priceintel.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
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
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.exception.BadRequestException;
import com.priceintel.backend.exception.ResourceNotFoundException;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;
import com.priceintel.backend.security.TenantContext;
import com.priceintel.backend.service.impl.AsyncBulkSearchProcessor;
import com.priceintel.backend.service.impl.BulkSearchService;

/** Searching again the rows of a bulk run that could not be searched. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BulkSearchRetryTest {

    @Mock BulkSearchJobRepository jobRepo;
    @Mock BulkSearchRowRepository rowRepo;
    @Mock AsyncBulkSearchProcessor processor;

    @InjectMocks BulkSearchService service;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private BulkSearchJob job(BulkSearchJob.Status status) {
        BulkSearchJob job = BulkSearchJob.builder().tenantId(1L).status(status)
                .totalRows(10).processedRows(10).foundRows(8).errorRows(2).build();
        when(jobRepo.findById(19L)).thenReturn(Optional.of(job));
        TenantContext.set(1L, false);
        return job;
    }

    @Test
    @DisplayName("failed rows go back to pending and the job is queued again")
    void requeuesFailedRows() {
        BulkSearchJob job = job(BulkSearchJob.Status.COMPLETED_WITH_ERRORS);
        BulkSearchRow row = BulkSearchRow.builder().status(BulkSearchRow.Status.ERROR)
                .message("refused").searchedAt(Instant.now()).build();
        when(rowRepo.findByJobIdAndStatus(19L, BulkSearchRow.Status.ERROR))
                .thenReturn(List.of(row));

        service.retryFailedRows(19L);

        assertThat(row.getStatus()).isEqualTo(BulkSearchRow.Status.PENDING);
        assertThat(row.getMessage()).isNull();
        assertThat(row.getSearchedAt()).isNull();
        assertThat(job.getStatus()).isEqualTo(BulkSearchJob.Status.PENDING);
        assertThat(job.getProcessedRows()).isEqualTo(9);
        assertThat(job.getErrorRows()).isZero();
        assertThat(job.getFoundRows()).isEqualTo(8);
        verify(processor).run(19L);
    }

    @Test
    @DisplayName("a run still going is refused")
    void refusesRunningJob() {
        job(BulkSearchJob.Status.PROCESSING);

        assertThatThrownBy(() -> service.retryFailedRows(19L))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("still running");
        verify(processor, never()).run(any());
    }

    @Test
    @DisplayName("nothing failed means nothing to retry")
    void refusesWhenNothingFailed() {
        job(BulkSearchJob.Status.COMPLETED);

        assertThatThrownBy(() -> service.retryFailedRows(19L))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("nothing to retry");
        verify(processor, never()).run(any());
    }

    @Test
    @DisplayName("another company's run is not found")
    void refusesOtherTenant() {
        job(BulkSearchJob.Status.COMPLETED_WITH_ERRORS);
        TenantContext.set(2L, false);

        assertThatThrownBy(() -> service.retryFailedRows(19L))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(processor, never()).run(any());
    }
}
