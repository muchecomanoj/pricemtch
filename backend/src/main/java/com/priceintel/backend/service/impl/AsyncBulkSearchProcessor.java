package com.priceintel.backend.service.impl;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.priceintel.backend.ai.OpenAiProperties;
import com.priceintel.backend.dto.request.ChannelSearchRequest;
import com.priceintel.backend.dto.request.Destination;
import com.priceintel.backend.dto.response.ChannelSearchResponse;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.repository.BulkSearchJobRepository;
import com.priceintel.backend.repository.BulkSearchRowRepository;
import com.priceintel.backend.security.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs a bulk product search in the background, several rows at a time.
 *
 * <p>Each row is one AI web search: 15-60 seconds of waiting, and no work here.
 * So rows are searched side by side. One after another, 300 rows would take
 * over two hours.</p>
 *
 * <h2>Isolation</h2>
 * <p>A row that fails is recorded and the run continues. A search that finds
 * nothing is a <em>result</em>, not an error, and is counted separately —
 * "we looked and there is nothing" and "we could not look" lead to different
 * actions and must not share a number.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AsyncBulkSearchProcessor {

    private final BulkSearchJobRepository jobRepo;
    private final BulkSearchRowRepository rowRepo;
    private final ChannelSearchPlanner planner;
    private final ObjectMapper objectMapper;

    /** Persist progress this often, so the screen moves without a write per row. */
    private static final int PROGRESS_FLUSH_EVERY = 5;

    /** Rows searched side by side. One until configured, as in tests that build this by hand. */
    private int rowsAtOnce = 1;

    @Autowired
    void setRowsAtOnce(OpenAiProperties props) {
        this.rowsAtOnce = Math.max(1, props.getProductSearchConcurrency());
    }

    /**
     * Pauses and stops asked for while a job is running, by job id.
     *
     * <p>Held here rather than written to the job: the worker saves its own copy
     * of the job as it goes, and would overwrite a status written from outside.
     * The worker reads this before each row, so a request takes effect once the
     * rows in hand are done. Lost on a restart,
     * which only means a run that was about to pause carries on instead.</p>
     */
    private final Map<Long, BulkSearchJob.Action> requests = new ConcurrentHashMap<>();

    /** Asks the worker to pause or stop the job before its next row. */
    public void request(Long jobId, BulkSearchJob.Action action) {
        requests.put(jobId, action);
    }

    /** Withdraws any pause or stop not yet acted on. */
    public void clearRequest(Long jobId) {
        requests.remove(jobId);
    }

    /** The pause or stop the worker has not reached yet, or null. */
    public BulkSearchJob.Action pendingRequest(Long jobId) {
        return requests.get(jobId);
    }

    @Async("importTaskExecutor")
    public void run(Long jobId) {
        BulkSearchJob job = jobRepo.findById(jobId).orElse(null);
        if (job == null) {
            log.warn("Bulk search job {} vanished before it started", jobId);
            return;
        }
        // The tenant lives in a ThreadLocal, which does not follow work across
        // the async boundary. Without this every search runs unscoped.
        try {
            if (job.getTenantId() != null) {
                TenantContext.set(job.getTenantId(), false);
            }
            process(job);
        } finally {
            TenantContext.clear();
        }
    }

    private void process(BulkSearchJob job) {
        // Paused or stopped while it waited in the queue: nothing to do, and
        // carrying on would undo what the user asked for.
        if (job.getStatus() == BulkSearchJob.Status.PAUSED
                || job.getStatus() == BulkSearchJob.Status.STOPPED) {
            requests.remove(job.getId());
            log.info("Bulk search job {} is {} — not starting it", job.getId(), job.getStatus());
            return;
        }
        job.setStatus(BulkSearchJob.Status.PROCESSING);
        job.setStartedAt(LocalDateTime.now());
        jobRepo.save(job);

        List<BulkSearchRow> rows = rowRepo.findByJobIdOrderByRowNumberAsc(job.getId());
        Destination destination = destinationOf(job);
        long started = System.currentTimeMillis();

        try {
            BulkSearchJob.Action halted = searchAll(job, rows, destination);
            recount(job);
            int left = job.getTotalRows() - job.getProcessedRows();
            if (halted == BulkSearchJob.Action.PAUSE) {
                job.setStatus(BulkSearchJob.Status.PAUSED);
                job.setMessage(String.format(
                        "Paused after %d of %d row(s). Resume to search the remaining %d.",
                        job.getProcessedRows(), job.getTotalRows(), left));
            } else if (halted == BulkSearchJob.Action.STOP) {
                job.setStatus(BulkSearchJob.Status.STOPPED);
                job.setMessage(String.format(
                        "Stopped after %d of %d row(s): %d found a match, %d found nothing, "
                                + "%d failed, %d not searched.",
                        job.getProcessedRows(), job.getTotalRows(), job.getFoundRows(),
                        job.getEmptyRows(), job.getErrorRows(), left));
            } else {
                job.setStatus(job.getErrorRows() > 0
                        ? BulkSearchJob.Status.COMPLETED_WITH_ERRORS : BulkSearchJob.Status.COMPLETED);
                job.setMessage(String.format(
                        "Searched %d row(s): %d found a match, %d found nothing, %d failed",
                        job.getTotalRows(), job.getFoundRows(), job.getEmptyRows(), job.getErrorRows()));
            }
        } catch (Exception e) {
            // Only reached if something outside a single row's handling breaks.
            // Rows already searched keep their results — the job is marked
            // COMPLETED_WITH_ERRORS rather than FAILED so that work is not
            // hidden behind a status nobody would think to open.
            log.error("Bulk search job {} stopped early", job.getId(), e);
            job.setStatus(job.getProcessedRows() > 0
                    ? BulkSearchJob.Status.COMPLETED_WITH_ERRORS : BulkSearchJob.Status.FAILED);
            job.setMessage("Stopped after " + job.getProcessedRows() + " of "
                    + job.getTotalRows() + " row(s): " + e.getMessage());
        } finally {
            requests.remove(job.getId());
            // A paused run is not finished, so it has no finish time yet.
            job.setFinishedAt(job.getStatus() == BulkSearchJob.Status.PAUSED
                    ? null : LocalDateTime.now());
            jobRepo.save(job);
            log.info("Bulk search job {} finished in {}s: {}", job.getId(),
                    (System.currentTimeMillis() - started) / 1000, job.getStatus());
        }
    }

    /**
     * Searches every row still waiting, {@link #rowsAtOnce} at a time.
     *
     * @return the pause or stop that ended it early, or null when every row was searched
     */
    private BulkSearchJob.Action searchAll(BulkSearchJob job, List<BulkSearchRow> rows,
            Destination destination) {
        // Skip anything already searched, so a job resumed after a restart
        // continues rather than paying for every row twice.
        Queue<BulkSearchRow> waiting = new ConcurrentLinkedQueue<>(rows.stream()
                .filter(r -> r.getStatus() == BulkSearchRow.Status.PENDING).toList());
        AtomicReference<BulkSearchJob.Action> halted = new AtomicReference<>();
        AtomicInteger done = new AtomicInteger();
        Long tenantId = job.getTenantId();

        Runnable worker = () -> {
            // The tenant is held per thread; see run().
            if (tenantId != null) {
                TenantContext.set(tenantId, false);
            }
            try {
                while (!waiting.isEmpty()) {
                    BulkSearchJob.Action asked = requests.get(job.getId());
                    if (asked != null) {
                        halted.set(asked);
                        return;
                    }
                    BulkSearchRow row = waiting.poll();
                    if (row == null) {
                        return;
                    }
                    searchOne(job, row, destination);
                    if (done.incrementAndGet() % PROGRESS_FLUSH_EVERY == 0) {
                        // One writer at a time: the workers share this job.
                        synchronized (job) {
                            recount(job);
                            jobRepo.save(job);
                        }
                    }
                }
            } finally {
                TenantContext.clear();
            }
        };

        List<Future<?>> running = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = Math.min(rowsAtOnce, waiting.size()); i > 0; i--) {
                running.add(pool.submit(worker));
            }
        }
        for (Future<?> f : running) {
            // Finished already: closing the pool waits. This only passes on a
            // failure that was not one row's own.
            if (f.state() == Future.State.FAILED) {
                throw new IllegalStateException(f.exceptionNow().getMessage(), f.exceptionNow());
            }
        }
        return halted.get();
    }

    /**
     * Recomputes the counters from the rows themselves.
     *
     * <p>Derived rather than incremented so a resumed job reports the truth: an
     * incrementing counter would start again from whatever was last flushed and
     * count the rows searched before the restart a second time, or not at all.</p>
     */
    private void recount(BulkSearchJob job) {
        int found = 0;
        int empty = 0;
        int errors = 0;
        int processed = 0;
        for (BulkSearchRow r : rowRepo.findByJobIdOrderByRowNumberAsc(job.getId())) {
            if (r.getStatus() == BulkSearchRow.Status.PENDING) {
                continue;
            }
            processed++;
            switch (r.getStatus()) {
                case FOUND -> found++;
                case ERROR -> errors++;
                default -> empty++;
            }
        }
        job.setProcessedRows(processed);
        job.setFoundRows(found);
        job.setEmptyRows(empty);
        job.setErrorRows(errors);
    }

    private void searchOne(BulkSearchJob job, BulkSearchRow row, Destination destination) {
        try {
            ChannelSearchRequest request = ChannelSearchRequest.builder()
                    .identifiers(identifiersOf(row))
                    .title(row.getInputTitle())
                    .brand(row.getInputBrand())
                    .judge(job.isJudge())
                    // The row wins when its own Region column named one, so a
                    // file that mixes countries searches each row where it is
                    // actually sold.
                    .region(row.getInputRegion() != null ? row.getInputRegion() : job.getRegion())
                    .destination(destination)
                    .maxResults(12)
                    .build();

            ChannelSearchResponse result = planner.search(request);

            row.setCorrelationId(result.getCorrelationId());
            row.setResolvedQuery(result.getResolvedQuery());
            row.setResolvedIdentifierType(result.getResolvedIdentifierType());
            row.setMessage(truncate(result.getMessage() != null
                    ? result.getMessage() : result.getNote()));
            row.setMatchCount(result.getMatches() == null ? 0 : result.getMatches().size());
            row.setRejectedCount(result.getRejected() == null ? 0 : result.getRejected().size());
            row.setMatchesJson(toJson(result.getMatches()));
            row.setRejectedJson(toJson(result.getRejected()));
            // "Searched and matched nothing" is a result, not a failure, and is
            // counted apart from "could not search" by recount() above.
            row.setStatus(statusOf(result));
            row.setSearchedAt(Instant.now());
        } catch (RuntimeException e) {
            log.warn("Bulk search row {} of job {} failed: {}",
                    row.getRowNumber(), job.getId(), e.getMessage());
            row.setStatus(BulkSearchRow.Status.ERROR);
            row.setMessage(truncate(e.getMessage()));
            row.setSearchedAt(Instant.now());
        }
        rowRepo.save(row);
    }

    private BulkSearchRow.Status statusOf(ChannelSearchResponse r) {
        // Nothing came back because a channel could not be searched (it timed
        // out, errored or rate-limited us). That is "not searched", not "nothing
        // matched": counting it as a result hides the rows that need another go.
        boolean empty = r.getItems() == null || r.getItems().isEmpty();
        if (empty && r.isRetryable()) {
            return BulkSearchRow.Status.ERROR;
        }
        String s = r.getStatus();
        if (s == null) {
            return BulkSearchRow.Status.NO_LISTINGS;
        }
        return switch (s) {
            case "FOUND" -> BulkSearchRow.Status.FOUND;
            case "NONE_MATCHED" -> BulkSearchRow.Status.NONE_MATCHED;
            case "NOT_JUDGED" -> BulkSearchRow.Status.NOT_JUDGED;
            case "PROVIDER_ERROR" -> BulkSearchRow.Status.ERROR;
            default -> BulkSearchRow.Status.NO_LISTINGS;
        };
    }

    /**
     * The identifiers this row supplied.
     *
     * <p>All of them are passed: the planner tries them in its own priority
     * order and moves on when one resolves nothing, so a row carrying both a UPC
     * and an ASIN gets two chances rather than one.</p>
     */
    private Map<String, String> identifiersOf(BulkSearchRow row) {
        Map<String, String> ids = new LinkedHashMap<>();
        put(ids, "ASIN", row.getInputAsin());
        put(ids, "UPC", row.getInputUpc());
        put(ids, "EAN", row.getInputEan());
        put(ids, "GTIN", row.getInputGtin());
        put(ids, "MPN", row.getInputMpn());
        return ids.isEmpty() ? null : ids;
    }

    private void put(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value.trim());
        }
    }

    private Destination destinationOf(BulkSearchJob job) {
        if (job.getDestinationCountry() == null && job.getDestinationPostalCode() == null) {
            return null;
        }
        return Destination.builder()
                .country(job.getDestinationCountry())
                .postalCode(job.getDestinationPostalCode())
                .build();
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.debug("Could not serialise bulk search results: {}", e.getMessage());
            return null;
        }
    }

    private String truncate(String s) {
        return s == null || s.length() <= 1000 ? s : s.substring(0, 1000);
    }
}
