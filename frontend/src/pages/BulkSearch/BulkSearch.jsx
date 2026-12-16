import { useEffect, useRef, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { useQuery, useMutation, useQueryClient, keepPreviousData } from '@tanstack/react-query'
import {
  FiUploadCloud, FiArrowRight, FiAlertCircle, FiCheckCircle, FiClock, FiTrash2, FiRefreshCw,
  FiPause, FiPlay, FiSquare,
} from 'react-icons/fi'
import PageHeader from '../../components/common/PageHeader'
import Card from '../../components/common/Card'
import Button from '../../components/common/Button'
import Pagination from '../../components/common/Pagination'
import EmptyState from '../../components/common/EmptyState'
import { useRetryCooldown } from '../../hooks/useRetryCooldown'
import { SkeletonRows } from '../../components/common/Skeleton'
import BulkSearchModal from './BulkSearchModal'
import BulkRow from './BulkRow'
import { useMinutesLeft, roughMinutes, secondsTaken, exactDuration, isPartTime } from './bulkTiming'
import { bulkSearchService, RUNNING, FINISHED, DELETABLE } from '../../services/bulkSearchService'
import { useDestination } from '../../hooks/useDestination'
import { useAuth, useWriteLock } from '../../context/AuthContext'
import { useNotification } from '../../context/NotificationContext'
import { formatDateTime } from '../../utils/format'
import { storefrontLabel } from '../../utils/marketplaces'
import { errorMessage } from '../../services/apiError'

const PAGE_SIZE = 25

// The outcomes are separate on purpose. "Searched and found nothing" is a bad
// identifier to correct; "couldn't search" (ERROR) is a failure to retry.
// Merging them into one count tells the user to do the wrong thing for half
// the rows. ERROR reads "Not searched", as on the row itself.
const OUTCOMES = [
  ['', 'All rows'],
  ['FOUND', 'Found something'],
  ['NONE_MATCHED', 'Nothing matched — listings rejected'],
  ['NO_LISTINGS', 'Nothing matched — no listings'],
  ['UNPRICED', 'No price'],
  ['NOT_JUDGED', 'Not reviewed'],
  ['ERROR', 'Not searched'],
]

// "competitor pricing.xlsx · United Kingdom". Jobs from before the region
// existed have none, and the name stands alone.
const jobName = (j, fallback) => {
  const name = j?.fileName || fallback
  const place = j?.region && storefrontLabel({ countryCode: j.region })
  return place ? `${name} · ${place}` : name
}

const JOB_TONE = {
  COMPLETED: 'green', COMPLETED_WITH_ERRORS: 'orange',
  FAILED: 'red', PROCESSING: 'blue', PENDING: 'slate',
  PAUSED: 'purple', STOPPED: 'red',
}

// The pill reads what is happening, including a pause or stop the worker has
// not reached yet — otherwise the click looks ignored for the few seconds it
// takes the row in hand to finish.
const jobPill = (j) => {
  if (j?.pendingAction === 'PAUSE') return { tone: 'purple', label: 'PAUSING…' }
  if (j?.pendingAction === 'STOP') return { tone: 'red', label: 'STOPPING…' }
  return { tone: JOB_TONE[j?.status] || 'slate', label: j?.status }
}

// Rows a stopped run never reached. They are still PENDING on the server, and
// Retry searches them along with any that failed.
const unreached = (j) => (j?.status === 'STOPPED'
  ? Math.max(0, (j.totalRows ?? 0) - (j.processedRows ?? 0)) : 0)

function Stat({ label, value, hint, tone }) {
  return (
    <div className="col-6 col-md-3">
      <div className="p-3 rounded-3" style={{ background: 'var(--app-bg)' }}>
        <div className={`h4 mb-0 ${tone || ''}`}>{value ?? 0}</div>
        <div className="fw-semibold small">{label}</div>
        {hint && <div className="text-muted" style={{ fontSize: 11 }}>{hint}</div>}
      </div>
    </div>
  )
}

// Time left while it runs, time taken once it is over.
function RunTime({ job, readAt }) {
  const minutesLeft = useMinutesLeft(job, readAt)
  const took = FINISHED.includes(job.status) ? secondsTaken(job) : null
  let text = null
  if (took != null) {
    const label = isPartTime(job) ? 'Last search took'
      : job.status === 'STOPPED' ? 'Stopped after'
      : job.status === 'FAILED' ? 'Failed after' : 'Completed in'
    text = <>{label} <strong>{exactDuration(took)}</strong> · {formatDateTime(job.finishedAt)}</>
  } else if (minutesLeft != null && !job.pendingAction) {
    const finish = new Date(readAt + minutesLeft * 60000)
      .toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })
    text = (
      <>
        Estimated time left: <strong>{roughMinutes(minutesLeft)}</strong>
        {job.status === 'PROCESSING' && <> · should finish around {finish}</>}
        {job.status === 'PENDING' && ' · waiting to start'}
        {job.status === 'PAUSED' && ' once resumed'}
      </>
    )
  }
  if (!text) return null
  return (
    <div className="d-flex align-items-center gap-2 small mb-2">
      <FiClock size={15} className="flex-shrink-0" /><span>{text}</span>
    </div>
  )
}

export default function BulkSearch() {
  const { jobId } = useParams()
  const navigate = useNavigate()
  const { destination } = useDestination()
  const [uploading, setUploading] = useState(false)
  const [status, setStatus] = useState('')
  const [page, setPage] = useState(1)

  const jobQ = useQuery({
    queryKey: ['bulkSearchJob', jobId],
    queryFn: () => bulkSearchService.job(jobId),
    enabled: !!jobId,
    // Rows land as they finish, so the job is re-read while it runs and stops
    // being polled the moment it is done.
    refetchInterval: (q) => (RUNNING.includes(q.state.data?.status) ? 5000 : false),
  })
  const job = jobQ.data
  const running = RUNNING.includes(job?.status)

  const rowsQ = useQuery({
    queryKey: ['bulkSearchRows', jobId, status, page],
    queryFn: () => bulkSearchService.rows(jobId, { status, page: page - 1, size: PAGE_SIZE }),
    enabled: !!jobId,
    placeholderData: keepPreviousData,
    // Re-fetched alongside the job rather than only at the end: on a 100-row
    // file that is the difference between results arriving for half an hour and
    // nothing arriving for half an hour.
    refetchInterval: running ? 5000 : false,
  })

  const historyQ = useQuery({
    queryKey: ['bulkSearchHistory'],
    queryFn: () => bulkSearchService.history({ size: 8 }),
  })

  const qc = useQueryClient()
  useEffect(() => { setPage(1) }, [status, jobId])

  // Rows stop polling when the job finishes, so read them once more at that
  // moment: the last few rows finish between the final two polls.
  const wasRunning = useRef(false)
  // One manual retry at a time, and a minute's pause when it left rows still
  // unsearched: a block by Amazon answers the next try the same way.
  const cooldown = useRetryCooldown(`bulk:${jobId}`)
  const { settle } = cooldown
  const errorRows = job?.errorRows
  useEffect(() => {
    // A retry can move rows between "Not searched" and "Nothing matched", so
    // the history line is refreshed too, or it contradicts the header.
    if (wasRunning.current && !running) {
      qc.invalidateQueries({ queryKey: ['bulkSearchRows', jobId] })
      qc.invalidateQueries({ queryKey: ['bulkSearchHistory'] })
      settle(errorRows > 0)
    }
    wasRunning.current = running
  }, [running, jobId, qc, settle, errorRows])

  const { can } = useAuth()
  const writeLock = useWriteLock()
  const { notify, confirm } = useNotification()

  // The refetch after a 404 is the point of it: someone else already deleted
  // that run, so the list is out of date. The backend's message says so.
  const removeJob = useMutation({
    mutationFn: (j) => bulkSearchService.remove(j.id),
    onSuccess: (_, j) => {
      notify.success(`Deleted the search for ${j.fileName || `job #${j.id}`}`)
      qc.invalidateQueries({ queryKey: ['bulkSearchHistory'] })
    },
    onError: (e) => {
      notify.error(errorMessage(e, 'That search could not be deleted.'))
      if (e?.response?.status === 404) qc.invalidateQueries({ queryKey: ['bulkSearchHistory'] })
    },
  })

  // POST .../retry answers 202 with the job back at PENDING. Writing that into
  // the cache restarts the 5-second polling at once (refetchInterval reads the
  // status), and the failed rows flip to Waiting one by one as it runs. No
  // success toast: nothing has been searched yet, and the progress card is
  // where the result arrives.
  const retry = useMutation({
    mutationFn: () => bulkSearchService.retry(jobId),
    onMutate: () => cooldown.markRetried(),
    onSuccess: (j) => {
      if (j) qc.setQueryData(['bulkSearchJob', jobId], (old) => ({ ...(old || {}), ...j }))
      qc.invalidateQueries({ queryKey: ['bulkSearchRows', jobId] })
      qc.invalidateQueries({ queryKey: ['bulkSearchHistory'] })
    },
    // 400 when the run is still going or nothing failed — a stale tab. The
    // message says which; re-reading the job puts the screen right.
    onError: (e) => {
      notify.error(errorMessage(e, 'The failed rows could not be retried.'))
      qc.invalidateQueries({ queryKey: ['bulkSearchJob', jobId] })
    },
  })
  const retryCount = (job?.errorRows ?? 0) + unreached(job)
  const canRetry = retryCount > 0 && FINISHED.includes(job?.status) && can('MANAGE_PRODUCTS')

  // Pause / resume / stop. The answer is written into the cache so the pill
  // and buttons change at once; a pause or stop on a running job comes back
  // with pendingAction set ("Pausing…") and polling carries on until the
  // worker reaches it. The backend's message is shown, as it says which.
  const control = useMutation({
    mutationFn: (action) => bulkSearchService[action](jobId),
    onSuccess: (j) => {
      if (j) qc.setQueryData(['bulkSearchJob', jobId], (old) => ({ ...(old || {}), ...j }))
      if (j?.message) notify.success(j.message)
      qc.invalidateQueries({ queryKey: ['bulkSearchRows', jobId] })
      qc.invalidateQueries({ queryKey: ['bulkSearchHistory'] })
    },
    // 400 when the run moved on meanwhile (it finished, or another tab paused
    // it). Re-reading the job puts the buttons right.
    onError: (e) => {
      notify.error(errorMessage(e, 'That could not be done.'))
      qc.invalidateQueries({ queryKey: ['bulkSearchJob', jobId] })
    },
  })
  const paused = job?.status === 'PAUSED'
  const pending = job?.pendingAction
  const canControl = can('MANAGE_PRODUCTS') && (running || paused)

  const onStop = async () => {
    const left = Math.max(0, (job.totalRows ?? 0) - (job.processedRows ?? 0))
    const ok = await confirm({
      title: 'Stop this search?',
      text: `The ${job.processedRows ?? 0} row${job.processedRows === 1 ? '' : 's'} already searched keep their results. `
        + `The other ${left} won't be searched — you can still run them later with Retry.`,
      confirmText: 'Stop search',
    })
    if (ok) control.mutate('stop')
  }

  const onDeleteJob = async (j) => {
    const ok = await confirm({
      title: `Delete the search for ${j.fileName || `job #${j.id}`}?`,
      text: `Its ${j.totalRows} row${j.totalRows === 1 ? '' : 's'} and results are removed. Products you saved from it stay in your catalogue.`,
      confirmText: 'Delete',
    })
    if (ok) removeJob.mutate(j)
  }

  const rows = rowsQ.data?.content ?? []

  return (
    <>
      <PageHeader title="Bulk Product Search"
        subtitle="Search the web for a whole spreadsheet of products at once."
        breadcrumb={[{ label: 'Home', to: '/dashboard' }, { label: 'Search', to: '/search' }, { label: 'Bulk' }]}
        actions={(
          <Button icon={FiUploadCloud} onClick={() => setUploading(true)}>Upload a file</Button>
        )} />

      <BulkSearchModal show={uploading} onClose={() => setUploading(false)} destination={destination}
        onStarted={(j) => { setUploading(false); navigate(`/search/bulk/${j.id}`) }} />

      {!jobId ? (
        <Card title="Past runs">
          {historyQ.isLoading ? <SkeletonRows rows={4} />
            : (historyQ.data?.content?.length ?? 0) === 0 ? (
              <EmptyState icon={FiUploadCloud} title="No bulk searches yet"
                message="Upload a spreadsheet of products and AI searches the web for every row. Nothing is added to your catalogue — you save what you want
                         afterwards." />
            ) : (
              <div className="d-flex flex-column gap-2">
                {historyQ.data.content.map((j) => (
                  <div key={j.id} className="result-card align-items-center">
                    <Link to={`/search/bulk/${j.id}`}
                      className="d-flex align-items-center gap-3 flex-grow-1 text-reset text-decoration-none"
                      style={{ minWidth: 0 }}>
                    <div className="flex-grow-1" style={{ minWidth: 0 }}>
                      <div className="d-flex align-items-center flex-wrap gap-2">
                        <span className={`mr-pill mr-pill--${jobPill(j).tone}`}>{jobPill(j).label}</span>
                        <span className="fw-semibold">{jobName(j, `Job #${j.id}`)}</span>
                      </div>
                      <div className="text-muted small mt-1">
                        {j.totalRows} row{j.totalRows === 1 ? '' : 's'}
                        {' · '}{j.foundRows ?? 0} found · {j.emptyRows ?? 0} empty · {j.errorRows ?? 0} not searched
                        {j.startedAt && <> · {formatDateTime(j.startedAt)}</>}
                        {FINISHED.includes(j.status) && !isPartTime(j) && secondsTaken(j) != null
                          && <> · took {exactDuration(secondsTaken(j))}</>}
                      </div>
                    </div>
                    <FiArrowRight className="flex-shrink-0" />
                    </Link>
                    {/* Finished or paused runs only: the backend refuses a running one. */}
                    {can('MANAGE_PRODUCTS') && DELETABLE.includes(j.status) && (
                      <button type="button" className="icon-btn flex-shrink-0" title="Delete this search"
                        disabled={removeJob.isPending} onClick={() => onDeleteJob(j)} {...writeLock}>
                        <FiTrash2 />
                      </button>
                    )}
                  </div>
                ))}
              </div>
            )}
        </Card>
      ) : (
        <>
          {/* ── Progress ─────────────────────────────────────────── */}
          <Card className="mb-3"
            title={jobName(job, `Job #${jobId}`)}
            subtitle={job?.judge === false ? 'AI review was skipped — every listing needs checking by hand' : undefined}
            actions={job && (
              <span className={`mr-pill mr-pill--${jobPill(job).tone}`}>{jobPill(job).label}</span>
            )}>
            {jobQ.isLoading ? <SkeletonRows rows={2} /> : !job ? (
              <div className="alert alert-danger py-2 small mb-0">That job could not be loaded.</div>
            ) : (
              <>
                <RunTime key={job.id} job={job} readAt={jobQ.dataUpdatedAt} />
                <div className="progress mb-3" style={{ height: 10 }}>
                  <div className={`progress-bar ${running ? 'progress-bar-striped progress-bar-animated' : ''}`}
                    style={{ width: `${job.totalRows ? Math.round((job.processedRows / job.totalRows) * 100) : 0}%` }} />
                </div>

                <div className="row g-2">
                  <Stat label="Rows" value={job.totalRows} hint={`${job.processedRows ?? 0} searched`} />
                  <Stat label="Found" value={job.foundRows} hint="review and save" tone="text-success" />
                  {/* Not merged with failures: nothing matched is a bad
                      identifier to fix, not a request to retry. */}
                  <Stat label="Nothing matched" value={job.emptyRows} hint="searched — no match or no price" />
                  <Stat label="Not searched" value={retryCount}
                    hint={unreached(job) ? `${unreached(job)} skipped by stop, ${job.errorRows ?? 0} failed — retry` : "the search didn't answer — retry"}
                    tone={retryCount ? 'text-warning-emphasis' : ''} />
                </div>

                {job.message && <div className="text-muted small mt-3">{job.message}</div>}

                {/* Pause / Resume / Stop. Neither pause nor stop is instant: the
                    row being searched finishes first, so the button says
                    "Pausing…" until the status changes. Resume while a pause is
                    still pending simply cancels it. */}
                {canControl && (
                  <div className="d-flex flex-wrap align-items-center gap-2 mt-3">
                    {running && pending !== 'PAUSE' && (
                      <Button write variant="outline-secondary" size="sm" icon={FiPause}
                        loading={control.isPending && control.variables === 'pause'}
                        disabled={control.isPending || pending === 'STOP'}
                        onClick={() => control.mutate('pause')}>
                        Pause
                      </Button>
                    )}
                    {running && pending === 'PAUSE' && (
                      <Button variant="outline-secondary" size="sm" icon={FiPause} disabled>Pausing…</Button>
                    )}
                    {(paused || pending === 'PAUSE') && (
                      <Button write variant="primary" size="sm" icon={FiPlay}
                        loading={control.isPending && control.variables === 'resume'}
                        disabled={control.isPending}
                        onClick={() => control.mutate('resume')}>
                        Resume
                      </Button>
                    )}
                    <Button write variant="outline-danger" size="sm" icon={FiSquare}
                      loading={control.isPending && control.variables === 'stop'}
                      disabled={control.isPending || pending === 'STOP'}
                      onClick={onStop}>
                      {pending === 'STOP' ? 'Stopping…' : 'Stop'}
                    </Button>
                    <span className="text-muted small">
                      {pending === 'STOP' ? 'Stopping once the rows being searched are done.'
                        : pending === 'PAUSE' ? 'Pausing once the rows being searched are done.'
                        : paused ? 'Resume carries on from the next row — nothing is searched twice.'
                        : 'Pause to carry on later, or stop if you don’t need the rest. Results so far are kept either way.'}
                    </span>
                  </div>
                )}

                {/* The count is in the button so the scale of what it starts is
                    plain — "Retry 235 failed rows", not a bare "Retry". */}
                {canRetry && (
                  <div className="d-flex flex-wrap align-items-center gap-2 mt-3">
                    <Button write variant="outline-primary" size="sm" icon={FiRefreshCw}
                      loading={retry.isPending} disabled={cooldown.secondsLeft > 0}
                      onClick={() => retry.mutate()}>
                      {cooldown.secondsLeft > 0
                        ? `Retry again in ${cooldown.secondsLeft}s`
                        : unreached(job) > 0
                          ? `Search ${retryCount} remaining row${retryCount === 1 ? '' : 's'}`
                          : `Retry ${job.errorRows} failed row${job.errorRows === 1 ? '' : 's'}`}
                    </Button>
                    <span className="text-muted small">
                      {cooldown.secondsLeft > 0
                        ? 'These rows were refused again. Retrying straight away usually gets the same answer.'
                        : unreached(job) > 0
                          ? 'Searches the rows this run never reached, plus any that failed. Rows already searched keep their result.'
                          : 'Only the rows that couldn’t be searched run again. Rows that found nothing keep their result.'}
                    </span>
                  </div>
                )}

                <div className="field-note mt-3" style={{ maxWidth: 'none' }}>
                  {running || paused ? <FiClock size={15} /> : <FiCheckCircle size={15} />}
                  <span>
                    {running
                      ? 'Still searching — rows appear here as they finish, and this keeps running if you leave the page.'
                      : paused ? 'Paused — the remaining rows wait until you resume. This stays paused even if the server restarts.'
                      : job.status === 'STOPPED' ? 'Stopped early.'
                      : 'Finished.'}{' '}
                    <strong>Nothing has been added to your catalogue.</strong> Open a row and use
                    Add to catalog on the listings you want.
                  </span>
                </div>
              </>
            )}
          </Card>

          {/* ── Rows ─────────────────────────────────────────────── */}
          <Card title={`Rows (${rowsQ.data?.totalElements ?? 0})`}
            actions={(
              <select className="form-select form-select-sm" style={{ maxWidth: 200 }}
                value={status} onChange={(e) => setStatus(e.target.value)}>
                {OUTCOMES.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
              </select>
            )}>
            {rowsQ.isLoading ? <SkeletonRows rows={5} />
              : rows.length === 0 ? (
                <EmptyState icon={FiAlertCircle} title={running ? 'Nothing finished yet' : 'No rows here'}
                  message={running
                    ? 'The first results will appear within a minute or so.'
                    : 'No rows match this filter.'} />
              ) : (
                <div className="d-flex flex-column gap-2">
                  {rows.map((r) => (
                    <BulkRow key={r.id} row={r} jobRegion={job?.region} jobStatus={job?.status} />
                  ))}
                </div>
              )}

            {(rowsQ.data?.totalPages ?? 1) > 1 && (
              <div className="d-flex justify-content-end mt-3 pt-3 border-top-soft">
                <Pagination page={page} totalPages={rowsQ.data.totalPages} onChange={setPage} />
              </div>
            )}
          </Card>
        </>
      )}
    </>
  )
}
