package com.priceintel.backend.controller;

import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.priceintel.backend.dto.request.Destination;
import com.priceintel.backend.dto.response.ApiResponse;
import com.priceintel.backend.dto.response.SaveRowResponse;
import com.priceintel.backend.entity.BulkSearchJob;
import com.priceintel.backend.entity.BulkSearchRow;
import com.priceintel.backend.service.impl.BulkSearchService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Bulk marketplace search from a CSV or XLSX upload (§13.1).
 *
 * <p>Searches only. Nothing found here enters the catalogue until a person opens
 * the results and saves a row — a bulk run over an unfamiliar list is exactly
 * where a wrong match would go unnoticed.</p>
 */
@RestController
@RequestMapping("/api/v1/search/bulk")
@RequiredArgsConstructor
@Tag(name = "Bulk Product Search",
        description = "Upload a file of products and search the marketplaces for all of them")
public class BulkSearchController {

    private static final String WRITE_ROLES = "hasAnyRole('ADMIN', 'MANAGER')";

    private final BulkSearchService service;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Upload a file and search every row on the marketplaces",
            description = "Runs in the background and returns immediately with a job id. Columns "
                    + "are detected from the headers using the same vocabulary as the product "
                    + "import — sku, title, brand, asin, upc, ean, gtin, mpn — so one file works "
                    + "for both.\n\n"
                    + "**This is slow, and that is not a fault.** Judging costs about 2,400 tokens "
                    + "against an 8,000/minute budget, so roughly three rows a minute: a 100-row "
                    + "file takes over half an hour. Rows run one at a time because firing them "
                    + "together would not finish sooner, only exhaust the shared quota faster. "
                    + "Poll the job for progress.\n\n"
                    + "Nothing is added to the catalogue. Save the rows you want afterwards.\n\n"
                    + "`region` is which country's storefront to search — `US`, `GB`, `IN` — the "
                    + "same list as a single search. Without it the run searches the marketplaces "
                    + "the account is authorised for, which is why a file of UK products used to "
                    + "come back empty. It is echoed on the job as `region`.\n\n"
                    + "A **Region** column in the file overrides it row by row, for a file that "
                    + "mixes countries. `country` and `postalCode` are a different thing: where the "
                    + "goods ship to, used to price delivery.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> start(
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "true") boolean judge,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String country,
            @RequestParam(required = false) String postalCode) {
        Destination destination = (country == null && postalCode == null) ? null
                : Destination.builder().country(country).postalCode(postalCode).build();
        BulkSearchJob job = service.start(file, judge, destination, region);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(job,
                "Search accepted — " + job.getTotalRows() + " row(s) queued. Poll for progress."));
    }

    @GetMapping("/{jobId}")
    @Operation(summary = "Progress and counts for one bulk search",
            description = "`foundRows` matched something; `emptyRows` were searched and matched "
                    + "nothing, which is a result rather than a failure; `errorRows` could not be "
                    + "searched at all. The three are counted apart because they need different "
                    + "responses from the user.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> status(@PathVariable Long jobId) {
        return ResponseEntity.ok(ApiResponse.success(service.get(jobId), "Bulk search status"));
    }

    @GetMapping("/{jobId}/rows")
    @Operation(summary = "The rows of a bulk search and what each one found",
            description = "`matchesJson` and `rejectedJson` hold the judged listings as the same "
                    + "shape the single-search endpoint returns. Filter with `status`: FOUND, "
                    + "NONE_MATCHED, NO_LISTINGS, NOT_JUDGED, ERROR or PENDING.")
    public ResponseEntity<ApiResponse<Page<BulkSearchRow>>> rows(
            @PathVariable Long jobId,
            @RequestParam(required = false) BulkSearchRow.Status status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success(
                service.rows(jobId, status, page, size), "Bulk search rows"));
    }

    @PostMapping("/{jobId}/rows/{rowId}/save")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Save one searched row into the catalogue, or update what is already there",
            description = "Creates the product with whatever identifiers the row carried, so a "
                    + "later competitor search resolves it exactly rather than by title.\n\n"
                    + "**Already in the catalogue is an answer, not an error.** When the product "
                    + "exists — recognised by identifier first, then SKU — nothing is written and "
                    + "the response comes back as `EXISTS` with a field-by-field `differences` "
                    + "list. Show it, ask the user, then call again with `update=true` to apply "
                    + "them. Calling with `update=false` never changes anything, so the dialog can "
                    + "always be dismissed safely.\n\n"
                    + "`status` is CREATED, EXISTS, UPDATED or UNCHANGED. A difference marked "
                    + "`advisory` is the marketplace price, which is what a seller charges on "
                    + "Amazon rather than what this catalogue should sell at — worth a second look "
                    + "before accepting.\n\n"
                    + "Pass `sku` to override the file's value, which may be blank or taken.\n\n"
                    + "Pass `marketplace` and `marketplaceItemId` together to save **one matched "
                    + "listing** rather than the row: its title, its identifiers and its price are "
                    + "used, and a row can produce one product per listing saved. The pair is "
                    + "echoed back in the response so a card can be matched to its answer. "
                    + "Saving the same listing twice returns the product it already made. Omit "
                    + "both to save the row itself, exactly as before.")
    public ResponseEntity<ApiResponse<SaveRowResponse>> save(
            @PathVariable Long jobId,
            @PathVariable Long rowId,
            @RequestParam(required = false) String sku,
            @RequestParam(defaultValue = "false") boolean update,
            @RequestParam(required = false) String marketplace,
            @RequestParam(required = false) String marketplaceItemId) {
        SaveRowResponse result = service.saveToCatalogue(
                jobId, rowId, sku, update, marketplace, marketplaceItemId);
        return ResponseEntity.ok(ApiResponse.success(result, result.getMessage()));
    }

    @PostMapping("/{jobId}/retry")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Search again the rows that could not be searched",
            description = "Resets this job's **ERROR** rows to PENDING and queues the job again. "
                    + "Rows that already got an answer, including those that found nothing, are "
                    + "left alone.\n\n"
                    + "Returns **202** with the job at `status: PENDING`; poll it as you would "
                    + "after an upload. **400** when the run is still going, or when no row "
                    + "failed — both messages are written to be shown.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> retry(@PathVariable Long jobId) {
        BulkSearchJob job = service.retryFailedRows(jobId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.success(job,
                job.getMessage()));
    }

    @PostMapping("/{jobId}/pause")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Pause a running search; resume it later from where it stopped",
            description = "Results so far are kept and the rows not yet searched wait.\n\n"
                    + "**Not instant.** A queued run comes back `status: PAUSED` straight away. A "
                    + "running one comes back still PROCESSING with `pendingAction: PAUSE`: the row "
                    + "being searched finishes first (usually seconds; up to about a minute if a "
                    + "scraper batch is being read). Show \"Pausing…\" while `pendingAction` is set "
                    + "and keep polling — the status turns PAUSED on its own.\n\n"
                    + "A paused run stays paused across a restart. **400** on a finished run, with "
                    + "a message written to be shown.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> pause(@PathVariable Long jobId) {
        BulkSearchJob job = service.pause(jobId);
        return ResponseEntity.ok(ApiResponse.success(job, job.getMessage()));
    }

    @PostMapping("/{jobId}/resume")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Carry a paused search on from the first row not yet searched",
            description = "Rows already searched are not searched again. Returns the job at "
                    + "`status: PENDING`; poll it as after an upload.\n\n"
                    + "Called while a pause is still pending (`pendingAction: PAUSE`), it cancels the "
                    + "pause and the run simply carries on. **400** for any run that is not paused.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> resume(@PathVariable Long jobId) {
        BulkSearchJob job = service.resume(jobId);
        return ResponseEntity.ok(ApiResponse.success(job, job.getMessage()));
    }

    @PostMapping("/{jobId}/stop")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "End a search early, keeping the results it already has",
            description = "Ends as `status: STOPPED`, which is finished: it can be deleted, and "
                    + "**Retry** searches the rows it never reached (they stay PENDING, shown as not "
                    + "searched) along with any that failed.\n\n"
                    + "A queued or paused run stops at once. A running one comes back with "
                    + "`pendingAction: STOP` and stops once the row in hand is done — show "
                    + "\"Stopping…\" meanwhile. **400** on a run that already finished.")
    public ResponseEntity<ApiResponse<BulkSearchJob>> stop(@PathVariable Long jobId) {
        BulkSearchJob job = service.stop(jobId);
        return ResponseEntity.ok(ApiResponse.success(job, job.getMessage()));
    }

    @DeleteMapping("/{jobId}")
    @PreAuthorize(WRITE_ROLES)
    @Operation(summary = "Delete one finished search from the history",
            description = "Removes the run, its rows and its results. **Products saved from it "
                    + "stay in the catalogue** — saving a row created a product that stands on its "
                    + "own, and only the record of which search found it goes. Say so in the "
                    + "confirmation, because it is the first thing anyone will ask.\n\n"
                    + "A run that is still PENDING or PROCESSING returns **400**: the background "
                    + "worker is writing to its rows. The message names how far along it is, and "
                    + "is written to be shown. Offer delete only on COMPLETED, STOPPED, PAUSED, "
                    + "COMPLETED_WITH_ERRORS and FAILED runs.\n\n"
                    + "Returns 200 with a `message` written to be shown as a toast — it names the "
                    + "file, the rows removed and the fact that saved products remain. Deleting a "
                    + "run that is already gone returns 404.")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable Long jobId) {
        return ResponseEntity.ok(ApiResponse.success(null, service.delete(jobId)));
    }

    @GetMapping
    @Operation(summary = "Bulk search history, newest first")
    public ResponseEntity<ApiResponse<Page<BulkSearchJob>>> history(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(ApiResponse.success(
                service.history(page, size), "Bulk search history"));
    }
}
