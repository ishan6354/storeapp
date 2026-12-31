import { getAiImagePreviewContentUrl } from '../../../lib/api/aiPreviews'
import { useDiscardAiImagePreview, useSaveAiImagePreview } from '../hooks/useAiImagePreviews'
import type { AiImagePreviewResultPayload } from '../types/ai'
import { useEffect, useState } from 'react'

import {
  useMutation,
  useQueryClient,
} from '@tanstack/react-query'

import { Link } from 'react-router'

import {
  ArrowLeft,
  BrainCircuit,
  CheckCircle2,
  Clock3,
  FileText,
  Image,
  LoaderCircle,
  XCircle,
  Ban,
} from 'lucide-react'

import {
  aiJobsQueryKey,
  cancelAiJob,
} from '../../../lib/api/ai'

import {
  useAiJob,
  useAiJobs,
} from '../hooks/useAiJobs'

import type {
  AiJobResponse,
  AiJobStatus,
  AiJobType,
} from '../types/ai'


function formatJobType(type: AiJobType): string {
  const labels: Record<AiJobType, string> = {
    DOCUMENT_INDEXING: 'Document indexing',
    RAG_QUESTION: 'Document question',
    IMAGE_GENERATION: 'Image generation',
  }

  return labels[type]
}


function formatJobStatus(status: AiJobStatus): string {
  const labels: Record<AiJobStatus, string> = {
    QUEUED: 'Queued',
    RUNNING: 'Running',
    CANCELLING: 'Cancelling',
    COMPLETED: 'Completed',
    FAILED: 'Failed',
    CANCELLED: 'Cancelled',
  }

  return labels[status]
}


function StatusIcon({ status }: { status: AiJobStatus }) {
  switch (status) {
    case 'COMPLETED':
      return <CheckCircle2 size={16} />

    case 'FAILED':
      return <XCircle size={16} />

    case 'CANCELLED':
      return <Ban size={16} />

    case 'RUNNING':
      return <LoaderCircle size={16} className="animate-spin" />

    default:
      return <Clock3 size={16} />
  }
}


function statusColor(status: AiJobStatus): string {
  const colors: Record<AiJobStatus, string> = {
    QUEUED: 'bg-amber-500/10 text-amber-400',
    RUNNING: 'bg-indigo-500/10 text-indigo-400',
    CANCELLING: 'bg-orange-500/10 text-orange-400',
    COMPLETED: 'bg-emerald-500/10 text-emerald-400',
    FAILED: 'bg-red-500/10 text-red-400',
    CANCELLED: 'bg-zinc-700/50 text-zinc-400',
  }

  return colors[status]
}


function jobIcon(type: AiJobType) {
  switch (type) {
    case 'DOCUMENT_INDEXING':
    case 'RAG_QUESTION':
      return <FileText size={19} />

    case 'IMAGE_GENERATION':
      return <Image size={19} />

    default:
      return <FileText size={19} />
  }
}


function formatDate(value: string | null): string {
  if (!value) return 'Not available'

  const date = new Date(value)

  if (Number.isNaN(date.getTime())) {
    return 'Unknown'
  }

  return new Intl.DateTimeFormat(undefined, {
    dateStyle: 'medium',
    timeStyle: 'short',
  }).format(date)
}

// ------------------------------------------------------------
// AI JOB TIMER
// ------------------------------------------------------------

function parseTimestamp(value: string | null): number | null {
  if (!value) return null

  const timestamp = Date.parse(value)

  return Number.isFinite(timestamp) ? timestamp : null
}

function formatDuration(milliseconds: number): string {
  const totalSeconds = Math.floor(
    Math.max(0, Number.isFinite(milliseconds) ? milliseconds : 0) / 1000,
  )

  const hours = Math.floor(totalSeconds / 3600)
  const minutes = Math.floor((totalSeconds % 3600) / 60)
  const seconds = totalSeconds % 60

  if (hours > 0) {
    return `${hours}h ${minutes}m ${seconds}s`
  }

  if (minutes > 0) {
    return `${minutes}m ${seconds}s`
  }

  return `${seconds}s`
}

function isActiveJob(status: AiJobStatus): boolean {
  return (
    status === 'QUEUED' ||
    status === 'RUNNING' ||
    status === 'CANCELLING'
  )
}

function getJobDurationLabel(
  job: AiJobResponse,
  now: number,
): string {
  const startedAt = parseTimestamp(job.startedAt)

  // Queued jobs show the time spent waiting for a worker.
  if (job.status === 'QUEUED') {
    const createdAt = parseTimestamp(job.createdAt)

    if (createdAt === null) {
      return 'Waiting · timing unavailable'
    }

    return `Waiting for ${formatDuration(now - createdAt)}`
  }

  // Active jobs use the actual worker start timestamp.
  if (job.status === 'RUNNING' || job.status === 'CANCELLING') {
    if (startedAt === null) {
      return 'Processing · start time unavailable'
    }

    const duration = formatDuration(now - startedAt)

    return job.status === 'CANCELLING'
      ? `Cancelling · worked for ${duration}`
      : `Working for ${duration}`
  }

  // A missing start timestamp must not produce a misleading duration.
  if (startedAt === null) {
    return 'Processing duration unavailable'
  }

  let finishedAt: number | null = null

  if (job.status === 'COMPLETED') {
    finishedAt =
      parseTimestamp(job.completedAt) ??
      parseTimestamp(job.updatedAt)
  } else if (job.status === 'FAILED') {
    finishedAt = parseTimestamp(job.updatedAt)
  } else if (job.status === 'CANCELLED') {
    finishedAt =
      parseTimestamp(job.cancelledAt) ??
      parseTimestamp(job.updatedAt)
  }

  if (finishedAt === null) {
    return 'Processing duration unavailable'
  }

  const duration = formatDuration(finishedAt - startedAt)

  return job.status === 'FAILED'
    ? `Ran for ${duration}`
    : `Worked for ${duration}`
}


function JobCard({
  job,
  selected,
  onSelect,
  onCancel,
  cancelling,
  now,
}: {
  job: AiJobResponse
  selected: boolean
  onSelect: () => void
  onCancel: () => void
  cancelling: boolean
  now: number
}) {
  const icon = jobIcon(job.jobType)

  const canCancel =
    job.status === 'QUEUED' ||
    job.status === 'RUNNING'

  return (
    <article
      className={`rounded-xl border bg-[#111116] p-4 transition ${
        selected
          ? 'border-indigo-500/60'
          : 'border-zinc-800 hover:border-zinc-700'
      }`}
    >
      <div className="flex items-start gap-3">

        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-indigo-500/10 text-indigo-400">
          {icon}
        </div>

        <div className="min-w-0 flex-1">

          <div className="flex flex-wrap items-center justify-between gap-2">

            <h3 className="text-sm font-semibold text-zinc-200">
              {formatJobType(job.jobType)}
            </h3>

            <span
              className={`inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-[11px] font-medium ${statusColor(job.status)}`}
            >
              <StatusIcon status={job.status} />
              {formatJobStatus(job.status)}
            </span>

          </div>

          <p className="mt-2 text-xs text-zinc-500">
            Created {formatDate(job.createdAt)}
          </p>
          <p className="mt-2 flex items-center gap-1.5 text-xs text-zinc-500">
            <Clock3 size={13} />
            {getJobDurationLabel(job, now)}
          </p>

          {job.status === 'RUNNING' && (
            <div className="mt-4">

              <div className="mb-2 flex justify-between text-xs">
                <span className="text-zinc-500">
                  {job.statusMessage || 'Processing'}
                </span>

                <span className="text-indigo-400">
                  {job.progressPercent}%
                </span>
              </div>

              <div className="h-1.5 overflow-hidden rounded-full bg-zinc-800">
                <div
                  className="h-full rounded-full bg-indigo-500 transition-all duration-300"
                  style={{
                    width: `${Math.max(0, Math.min(100, job.progressPercent))}%`,
                  }}
                />
              </div>

            </div>
          )}

          <div className="mt-4 flex items-center justify-between gap-3">

            <button
              type="button"
              onClick={onSelect}
              className="text-xs font-medium text-indigo-400 transition hover:text-indigo-300"
            >
              {selected ? 'Selected' : 'View details'}
            </button>

            {canCancel && (
              <button
                type="button"
                onClick={onCancel}
                disabled={cancelling}
                className="text-xs font-medium text-red-400 transition hover:text-red-300 disabled:opacity-40"
              >
                {cancelling ? 'Cancelling...' : 'Cancel job'}
              </button>
            )}

          </div>

        </div>
      </div>
    </article>
  )
}


function parseImagePreviewPayload(
  job: AiJobResponse,
): AiImagePreviewResultPayload | null {
  if (job.jobType !== 'IMAGE_GENERATION' || !job.resultPayload) {
    return null
  }

  try {
    const value: unknown = JSON.parse(job.resultPayload)

    if (!value || typeof value !== 'object') {
      return null
    }

    const payload = value as Record<string, unknown>

    if (
      typeof payload.previewId !== 'string' ||
      payload.previewId.length === 0 ||
      payload.contentType !== 'image/png' ||
      typeof payload.width !== 'number' ||
      typeof payload.height !== 'number' ||
      typeof payload.sizeBytes !== 'number' ||
      typeof payload.checksumSha256 !== 'string' ||
      typeof payload.expiresAt !== 'string'
    ) {
      return null
    }

    return payload as unknown as AiImagePreviewResultPayload
  } catch {
    return null
  }
}

function formatPreviewSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`

  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function JobDetails({
  job,
  now,
}: {
  job: AiJobResponse
  now: number
}) {
  const preview = parseImagePreviewPayload(job)

  const savePreviewMutation = useSaveAiImagePreview(job.id)
  const discardPreviewMutation = useDiscardAiImagePreview(job.id)

  const [failedPreviewId, setFailedPreviewId] = useState<string | null>(null)

  const previewSaved =
    preview !== null &&
    savePreviewMutation.isSuccess &&
    savePreviewMutation.variables === preview.previewId

  const previewDiscarded =
    preview !== null &&
    discardPreviewMutation.isSuccess &&
    discardPreviewMutation.variables === preview.previewId

  const handleDiscard = () => {
    if (!preview) return

    const confirmed = window.confirm(
      'Discard this generated image preview? It will no longer be available.',
    )

    if (confirmed) {
      discardPreviewMutation.mutate(preview.previewId)
    }
  }

  return (
    <section className="rounded-xl border border-zinc-800 bg-[#111116] p-5">
      <div className="flex items-center justify-between gap-3">
        <h2 className="font-semibold text-zinc-100">
          Job details
        </h2>

        <span className={`rounded-md px-2 py-1 text-xs ${statusColor(job.status)}`}>
          {formatJobStatus(job.status)}
        </span>
      </div>

      <div className="mt-5 space-y-4 text-sm">
        <DetailRow label="Job ID" value={job.id} />

        <DetailRow
          label="Operation"
          value={formatJobType(job.jobType)}
        />

        <DetailRow
          label="Input object"
          value={job.inputObjectId || 'None'}
        />

        <DetailRow
          label="Output object"
          value={job.outputObjectId || 'None'}
        />

        <DetailRow
          label="Created"
          value={formatDate(job.createdAt)}
        />

        <DetailRow
          label="Started"
          value={formatDate(job.startedAt)}
        />

        <DetailRow
          label="Completed"
          value={formatDate(job.completedAt)}
        />

        <DetailRow
          label="Processing time"
          value={getJobDurationLabel(job, now)}
        />

        <DetailRow
          label="Attempts"
          value={`${job.attemptCount} / ${job.maxAttempts}`}
        />
      </div>

      {job.statusMessage && (
        <div className="mt-6 border-t border-zinc-800 pt-5">
          <p className="text-xs font-semibold uppercase tracking-wide text-zinc-500">
            Processing message
          </p>

          <p className="mt-2 text-sm text-zinc-300">
            {job.statusMessage}
          </p>
        </div>
      )}

      {preview && job.status === 'COMPLETED' && (
        <section className="mt-6 border-t border-zinc-800 pt-5">
          <div className="mb-4">
            <p className="text-xs font-semibold uppercase tracking-wide text-indigo-300">
              Generated image
            </p>

            <p className="mt-1 text-sm text-zinc-400">
              Your image is ready. Save it to My Files to keep it permanently.
            </p>
          </div>

          {!previewSaved && !previewDiscarded && (
            <div className="overflow-hidden rounded-xl border border-white/[0.08] bg-[#09090b]">
              {failedPreviewId !== preview.previewId ? (
                <img
                  src={getAiImagePreviewContentUrl(preview.previewId)}
                  alt="AI-generated image preview"
                  crossOrigin="use-credentials"
                  onLoad={() => setFailedPreviewId(null)}
                  onError={() => setFailedPreviewId(preview.previewId)}
                  className="max-h-[520px] w-full object-contain"
                />
              ) : (
                <div className="flex min-h-56 flex-col items-center justify-center px-6 py-10 text-center">
                  <p className="text-sm font-medium text-zinc-300">
                    Preview unavailable
                  </p>

                  <p className="mt-2 max-w-sm text-xs leading-5 text-zinc-500">
                    This preview may have expired or already been saved or discarded.
                    You can still try the save operation.
                  </p>
                </div>
              )}
            </div>
          )}

          <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-4">
            <div className="rounded-lg bg-white/[0.03] p-3">
              <p className="text-[11px] text-zinc-500">Dimensions</p>
              <p className="mt-1 text-sm font-medium text-zinc-200">
                {preview.width} × {preview.height}
              </p>
            </div>

            <div className="rounded-lg bg-white/[0.03] p-3">
              <p className="text-[11px] text-zinc-500">File size</p>
              <p className="mt-1 text-sm font-medium text-zinc-200">
                {formatPreviewSize(preview.sizeBytes)}
              </p>
            </div>

            <div className="rounded-lg bg-white/[0.03] p-3">
              <p className="text-[11px] text-zinc-500">Generation time</p>
              <p className="mt-1 text-sm font-medium text-zinc-200">
                {typeof preview.generationDurationMs === 'number'
                  ? formatDuration(preview.generationDurationMs)
                  : 'Unavailable'}
              </p>
            </div>

            <div className="rounded-lg bg-white/[0.03] p-3">
              <p className="text-[11px] text-zinc-500">Expires</p>
              <p className="mt-1 text-sm font-medium text-zinc-200">
                {formatDate(preview.expiresAt)}
              </p>
            </div>
          </div>

          {preview.generationSeed != null && (
            <div className="mt-3">
              <DetailRow
                label="Generation seed"
                value={String(preview.generationSeed)}
              />
            </div>
          )}

          {previewSaved && (
            <div className="mt-5 rounded-lg border border-emerald-800/50 bg-emerald-950/20 p-4">
              <p className="text-sm font-semibold text-emerald-400">
                Image saved to My Files
              </p>

              <p className="mt-2 break-all text-xs text-zinc-400">
                {savePreviewMutation.data.originalFilename}
              </p>

              <p className="mt-1 break-all text-xs text-zinc-500">
                Object ID: {savePreviewMutation.data.id}
              </p>

              <a
                href="/files"
                className="mt-4 inline-flex rounded-lg bg-emerald-600/90 px-4 py-2 text-xs font-semibold text-white transition hover:bg-emerald-500"
              >
                View My Files
              </a>
            </div>
          )}

          {previewDiscarded && (
            <div className="mt-5 rounded-lg border border-zinc-700 bg-white/[0.03] p-4">
              <p className="text-sm font-medium text-zinc-300">
                Preview discarded
              </p>
              <p className="mt-1 text-xs text-zinc-500">
                This temporary image is no longer available.
              </p>
            </div>
          )}

          {!previewSaved && !previewDiscarded && (
            <div className="mt-5 flex flex-wrap gap-3">
              <button
                type="button"
                onClick={() => savePreviewMutation.mutate(preview.previewId)}
                disabled={
                  savePreviewMutation.isPending ||
                  discardPreviewMutation.isPending
                }
                className="rounded-lg bg-indigo-600 px-5 py-2.5 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:cursor-not-allowed disabled:opacity-50"
              >
                {savePreviewMutation.isPending
                  ? 'Saving...'
                  : 'Save to My Files'}
              </button>

              <button
                type="button"
                onClick={handleDiscard}
                disabled={
                  discardPreviewMutation.isPending ||
                  savePreviewMutation.isPending
                }
                className="rounded-lg border border-zinc-700 px-5 py-2.5 text-sm font-medium text-zinc-300 transition hover:border-red-500/40 hover:text-red-400 disabled:cursor-not-allowed disabled:opacity-50"
              >
                {discardPreviewMutation.isPending
                  ? 'Discarding...'
                  : 'Discard preview'}
              </button>
            </div>
          )}

          {savePreviewMutation.isError && (
            <p role="alert" className="mt-3 text-sm text-red-400">
              Could not save image: {savePreviewMutation.error.message}
            </p>
          )}

          {discardPreviewMutation.isError && (
            <p role="alert" className="mt-3 text-sm text-red-400">
              Could not discard preview: {discardPreviewMutation.error.message}
            </p>
          )}
        </section>
      )}

      {job.resultPayload && !preview && (
        <div className="mt-6 border-t border-zinc-800 pt-5">
          <p className="text-xs font-semibold uppercase tracking-wide text-zinc-500">
            Result
          </p>

          <pre className="mt-3 max-h-80 overflow-auto whitespace-pre-wrap break-words rounded-lg bg-[#09090b] p-4 text-xs leading-6 text-zinc-300">
            {job.resultPayload}
          </pre>
        </div>
      )}

      {job.status === 'FAILED' && (
        <div className="mt-6 rounded-lg border border-red-900/50 bg-red-950/20 p-4">
          <p className="text-sm font-semibold text-red-400">
            Processing failed
          </p>

          {job.errorCode && (
            <p className="mt-2 text-xs text-red-300">
              Code: {job.errorCode}
            </p>
          )}

          {job.errorMessage && (
            <p className="mt-2 text-sm text-zinc-400">
              {job.errorMessage}
            </p>
          )}
        </div>
      )}
    </section>
  )
}

function DetailRow({
  label,
  value,
}: {
  label: string
  value: string
}) {
  return (
    <div className="flex flex-col gap-1 sm:flex-row sm:items-start sm:justify-between">

      <span className="text-xs text-zinc-500">
        {label}
      </span>

      <span className="break-all text-xs text-zinc-300 sm:max-w-[65%] sm:text-right">
        {value}
      </span>

    </div>
  )
}


export default function AiActivityPage() {
  const [page, setPage] = useState(0)
  const [selectedJobId, setSelectedJobId] = useState<string | null>(null)
  const [now, setNow] = useState(() => Date.now())

  const queryClient = useQueryClient()

  const jobsQuery = useAiJobs(page, 20)
  const selectedJobQuery = useAiJob(selectedJobId)

  const cancelMutation = useMutation({
    mutationFn: cancelAiJob,

    onSuccess: async (updatedJob) => {
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: aiJobsQueryKey,
        }),

        queryClient.invalidateQueries({
          queryKey: [...aiJobsQueryKey, 'detail', updatedJob.id],
        }),
      ])
    },
  })

  const jobs = jobsQuery.data?.content ?? []

// Update elapsed time once per second while any job is active.
  const hasActiveJobs =
    jobs.some((job) => isActiveJob(job.status)) ||
    (
      selectedJobQuery.data !== undefined &&
      isActiveJob(selectedJobQuery.data.status)
    )

  useEffect(() => {
    if (!hasActiveJobs) {
      return
    }

    

    const intervalId = window.setInterval(() => {
      setNow(Date.now())
    }, 1000)

    return () => {
      window.clearInterval(intervalId)
    }
  }, [hasActiveJobs])

  return (
    <main className="min-h-screen bg-[#09090b] px-5 py-9 text-zinc-100 sm:px-8">

      <div className="mx-auto max-w-6xl">

        <header className="mb-9">

          <Link
            to="/"
            className="mb-5 inline-flex items-center gap-2 text-sm text-zinc-500 transition hover:text-indigo-400"
          >
            <ArrowLeft size={16} />
            StoreApp
          </Link>

          <div className="flex items-center gap-3">

            <div className="flex h-11 w-11 items-center justify-center rounded-xl bg-indigo-500/10 text-indigo-400">
              <BrainCircuit size={22} />
            </div>

            <div>
              <h1 className="text-2xl font-semibold tracking-tight">
                AI Activity
              </h1>

              <p className="mt-1 text-sm text-zinc-500">
                Monitor your AI processing jobs.
              </p>
            </div>

          </div>

        </header>

        {cancelMutation.isError && (
          <div role="alert" className="mb-5 rounded-lg border border-red-900/50 bg-red-950/20 p-3 text-sm text-red-300">
            {cancelMutation.error.message}
          </div>
        )}

        <div className="grid items-start gap-5 lg:grid-cols-[1fr_0.9fr]">

          <section>

            <div className="mb-4 flex items-center justify-between">
              <h2 className="text-sm font-semibold text-zinc-200">
                Job history
              </h2>

              <span className="text-xs text-zinc-500">
                {jobsQuery.data?.totalElements ?? 0} jobs
              </span>
            </div>

            {jobsQuery.isPending && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-10 text-center text-sm text-zinc-500">
                Loading AI activity...
              </div>
            )}

            {jobsQuery.isError && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-8 text-center">

                <p className="text-sm font-medium text-zinc-300">
                  Unable to load AI activity
                </p>

                <p className="mt-2 text-xs text-zinc-500">
                  {jobsQuery.error.message}
                </p>

              </div>
            )}

            {jobsQuery.isSuccess && jobs.length === 0 && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-10 text-center">

                <BrainCircuit className="mx-auto text-zinc-600" size={30} />

                <p className="mt-4 text-sm font-medium text-zinc-300">
                  No AI jobs yet
                </p>

                <p className="mt-2 text-xs text-zinc-500">
                  Your AI processing activity will appear here.
                </p>

              </div>
            )}

            <div className="space-y-3">

              {jobs.map((job) => (
                <JobCard
                  key={job.id}
                  job={job}
                  selected={selectedJobId === job.id}
                  onSelect={() => {
                    setSelectedJobId(
                      selectedJobId === job.id ? null : job.id,
                    )
                  }}
                  onCancel={() => cancelMutation.mutate(job.id)}
                  cancelling={
                    cancelMutation.isPending &&
                    cancelMutation.variables === job.id
                  }
                  now={now}

                />
              ))}

            </div>

            {jobsQuery.data && jobsQuery.data.totalPages > 1 && (
              <div className="mt-5 flex items-center justify-between">

                <p className="text-xs text-zinc-500">
                  Page {page + 1} of {jobsQuery.data.totalPages}
                </p>

                <div className="flex gap-2">

                  <button
                    type="button"
                    onClick={() => setPage((current) => current - 1)}
                    disabled={jobsQuery.data.first}
                    className="rounded-lg border border-zinc-800 px-3 py-2 text-xs text-zinc-300 disabled:opacity-30"
                  >
                    Previous
                  </button>

                  <button
                    type="button"
                    onClick={() => setPage((current) => current + 1)}
                    disabled={jobsQuery.data.last}
                    className="rounded-lg border border-zinc-800 px-3 py-2 text-xs text-zinc-300 disabled:opacity-30"
                  >
                    Next
                  </button>

                </div>

              </div>
            )}

          </section>

          <section>

            {selectedJobId === null && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-8 text-center">

                <BrainCircuit size={28} className="mx-auto text-zinc-600" />

                <p className="mt-4 text-sm font-medium text-zinc-300">
                  Select a job
                </p>

                <p className="mt-2 text-xs text-zinc-500">
                  Choose a job to inspect its processing details.
                </p>

              </div>
            )}

            {selectedJobId !== null && selectedJobQuery.isPending && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-8 text-center text-sm text-zinc-500">
                Loading job details...
              </div>
            )}

            {selectedJobQuery.isError && (
              <div className="rounded-xl border border-zinc-800 bg-[#111116] p-6 text-sm text-red-400">
                {selectedJobQuery.error.message}
              </div>
            )}

            {selectedJobQuery.data && (
              <JobDetails job={selectedJobQuery.data} now={now} />
            )}

          </section>

        </div>

      </div>
    </main>
  )
}
