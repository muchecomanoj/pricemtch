import { useState } from 'react'

// How long a bulk run will take, and how long it took.

// Rows a minute, measured 15 Dec 2026: 30 UK rows at 20 side by side, about 26 seconds each. Rounded down, so a first
// estimate is more likely to be beaten than missed.
export const ROWS_PER_MIN = 40

// How many minutes of real progress weigh as much as the starting ROWS_PER_MIN. Rows
// are searched side by side and finish in bunches, so going by progress alone would jump about at first.
const GUESS_WEIGHT_MIN = 0.5

/**
 * Minutes left on a running or paused job, or null when there is nothing to say.
 *
 * Progress is timed from when this page first saw the run, by the browser's own
 * clock. The server's startedAt has no time zone, so comparing it with the
 * browser's clock would be wrong for anyone in another country.
 *
 * @param readAt when the job was last read (ms)
 */
export function useMinutesLeft(job, readAt) {
  const [base, setBase] = useState(null)
  const done = job?.processedRows ?? 0
  const key = job?.status === 'PROCESSING' ? `${job.id}:${job.startedAt}` : null
  if (key && base?.key !== key) setBase({ key, done, at: readAt })

  if (!job || !['PENDING', 'PROCESSING', 'PAUSED'].includes(job.status)) return null
  const left = (job.totalRows ?? 0) - done
  if (left <= 0) return null

  if (!key || base?.key !== key) return left / ROWS_PER_MIN
  const spent = Math.max(0, (readAt - base.at) / 60000)
  const rate = (Math.max(0, done - base.done) + ROWS_PER_MIN * GUESS_WEIGHT_MIN) / (spent + GUESS_WEIGHT_MIN)
  return left / rate
}

const plural = (n, unit) => `${n} ${unit}${n === 1 ? '' : 's'}`

/** "about 3 minutes", "about 1 hour 5 minutes". */
export function roughMinutes(minutes) {
  if (minutes < 0.75) return 'less than a minute'
  const mins = Math.ceil(minutes)
  if (mins < 60) return `about ${plural(mins, 'minute')}`
  const m = mins % 60
  return `about ${plural(Math.floor(mins / 60), 'hour')}${m ? ` ${plural(m, 'minute')}` : ''}`
}

/** Seconds a finished run took, or null. Both times are the server's, so zones cancel out. */
export function secondsTaken(job) {
  if (!job?.startedAt || !job?.finishedAt) return null
  const s = Math.round((new Date(job.finishedAt) - new Date(job.startedAt)) / 1000)
  return Number.isFinite(s) && s >= 0 ? s : null
}

/** "45 sec", "2 min 21 sec", "1 hr 5 min". */
export function exactDuration(seconds) {
  if (seconds < 60) return `${seconds} sec`
  const min = Math.floor(seconds / 60)
  if (min < 60) return seconds % 60 ? `${min} min ${seconds % 60} sec` : `${min} min`
  return min % 60 ? `${Math.floor(min / 60)} hr ${min % 60} min` : `${Math.floor(min / 60)} hr`
}

/**
 * Whether the recorded time covers only the latest part of the run. A resume, a
 * retry or a server restart sets startedAt again, long after the upload.
 */
export function isPartTime(job) {
  if (!job?.createdAt || !job?.startedAt) return false
  return new Date(job.startedAt) - new Date(job.createdAt) > 60000
}
