import SharedLinksDialog from '../../../components/SharedLinksDialog'
import { useCreateAiJob } from '../../ai/hooks/useCreateAiJob'
import { useMemo, useRef, useState } from 'react'

import {
  useMutation,
  useQueryClient,
} from '@tanstack/react-query'

import { Link } from 'react-router'

import {
  Activity,
  ArrowLeft,
  X,
  Download,
  File,
  FileImage,
  FileText,
  FolderOpen,
  Search,
  Trash2,
  UploadCloud,

  Link2,
} from 'lucide-react'

import {
  useObjectAvailability,
  useObjects,
  useUploadObject,
} from '../hooks/useObjects'

import {
  deleteObject,
  downloadObject,
  objectQueryKey,
  uploadFileInParts,
} from '../../../lib/api/objects'

import type {
  ObjectAvailabilityStatus,
  ObjectResponse,
  UploadProgress,
} from '../types/files'

import { connectToUploadProgress } from '../../../lib/websocket/uploadProgress'

import type {
  UploadProgressEvent,
} from '../types/files'


function formatFileSize(bytes: number): string {
  if (bytes === 0) return '0 B'

  const units = ['B', 'KB', 'MB', 'GB', 'TB']

  const index = Math.min(
    Math.floor(Math.log(bytes) / Math.log(1024)),
    units.length - 1,
  )

  const value = bytes / Math.pow(1024, index)

  return `${value.toFixed(index === 0 ? 0 : 2)} ${units[index]}`
}


function formatDate(value: string): string {
  const date = new Date(value)

  if (Number.isNaN(date.getTime())) {
    return 'Unknown'
  }

  return new Intl.DateTimeFormat(undefined, {
    dateStyle: 'medium',
    timeStyle: 'short',
  }).format(date)
}


function getFileIcon(contentType: string) {
  if (contentType.startsWith('image/')) {
    return FileImage
  }

  if (
    contentType.includes('pdf') ||
    contentType.includes('document') ||
    contentType.includes('text')
  ) {
    return FileText
  }

  return File
}



// ------------------------------------------------------------
// OBJECT AVAILABILITY PRESENTATION
// ------------------------------------------------------------

function availabilityLabel(status: ObjectAvailabilityStatus): string {
  const labels: Record<ObjectAvailabilityStatus, string> = {
    HEALTHY: 'Healthy',
    DEGRADED: 'Degraded',
    TEMPORARILY_UNAVAILABLE: 'Temporarily unavailable',
    NO_VERIFIED_COPY: 'No verified copy',
    CONFIRMED_LOSS: 'Confirmed loss',
  }

  return labels[status]
}

function availabilityColor(status: ObjectAvailabilityStatus): string {
  const colors: Record<ObjectAvailabilityStatus, string> = {
    HEALTHY: 'bg-emerald-500/10 text-emerald-400',
    DEGRADED: 'bg-amber-500/10 text-amber-400',
    TEMPORARILY_UNAVAILABLE: 'bg-orange-500/10 text-orange-400',
    NO_VERIFIED_COPY: 'bg-red-500/10 text-red-300',
    CONFIRMED_LOSS: 'bg-red-500/15 text-red-400',
  }

  return colors[status]
}

// ------------------------------------------------------------
// OBJECT AVAILABILITY DIALOG
// ------------------------------------------------------------

function AvailabilityDialog({
  objectId,
  onClose,
}: {
  objectId: string
  onClose: () => void
}) {
  const availabilityQuery = useObjectAvailability(objectId)
  const data = availabilityQuery.data

  const counts = data
    ? [
        { label: 'Total chunks', value: data.totalChunks },
        { label: 'Healthy chunks', value: data.healthyChunks },
        { label: 'Degraded chunks', value: data.degradedChunks },
        {
          label: 'Temporarily unavailable',
          value: data.temporarilyUnavailableChunks,
        },
        {
          label: 'Without verified copy',
          value: data.noVerifiedCopyChunks,
        },
        { label: 'Confirmed lost', value: data.confirmedLostChunks },
      ]
    : []

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
      <section
        role="dialog"
        aria-modal="true"
        aria-labelledby="availability-title"
        className="w-full max-w-lg rounded-2xl border border-zinc-800 bg-[#111116] p-5 shadow-2xl sm:p-6"
      >
        <div className="flex items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-2 text-indigo-400">
              <Activity size={17} />
              <span className="text-xs font-medium">Distributed storage</span>
            </div>

            <h2
              id="availability-title"
              className="mt-2 text-lg font-semibold text-white"
            >
              Object availability
            </h2>

            <p className="mt-1 break-all text-xs text-zinc-500">
              {objectId}
            </p>
          </div>

          <button
            type="button"
            onClick={onClose}
            aria-label="Close availability dialog"
            className="rounded-lg p-2 text-zinc-400 transition hover:bg-zinc-800 hover:text-white"
          >
            <X size={18} />
          </button>
        </div>

        {availabilityQuery.isPending && (
          <div className="py-12 text-center text-sm text-zinc-400">
            Loading availability assessment...
          </div>
        )}

        {availabilityQuery.isError && (
          <div className="mt-6 rounded-lg border border-red-900/50 bg-red-950/20 p-4">
            <p className="text-sm font-medium text-red-400">
              Unable to retrieve availability
            </p>

            <p className="mt-2 text-xs text-zinc-400">
              {availabilityQuery.error.message}
            </p>

            <button
              type="button"
              onClick={() => void availabilityQuery.refetch()}
              className="mt-4 rounded-lg border border-zinc-700 px-3 py-2 text-xs text-zinc-300 transition hover:border-indigo-500/50"
            >
              Try again
            </button>
          </div>
        )}

        {data && (
          <>
            <div className="mt-6 rounded-xl border border-zinc-800 bg-[#09090b] p-4">
              <p className="text-xs text-zinc-500">
                Overall availability
              </p>

              <span
                className={`mt-3 inline-flex rounded-lg px-3 py-2 text-sm font-semibold ${availabilityColor(data.status)}`}
              >
                {availabilityLabel(data.status)}
              </span>

              <p className="mt-3 text-xs leading-5 text-zinc-500">
                Assessment of the object's distributed chunks and
                their currently verified replicas.
              </p>
            </div>

            <div className="mt-5">
              <h3 className="mb-3 text-xs font-semibold uppercase tracking-wide text-zinc-500">
                Chunk breakdown
              </h3>

              <div className="grid grid-cols-2 gap-3">
                {counts.map((item) => (
                  <div
                    key={item.label}
                    className="rounded-lg border border-zinc-800 bg-[#09090b] p-3"
                  >
                    <p className="text-2xl font-semibold text-zinc-200">
                      {item.value}
                    </p>

                    <p className="mt-1 text-xs text-zinc-500">
                      {item.label}
                    </p>
                  </div>
                ))}
              </div>
            </div>
          </>
        )}
      </section>
    </div>
  )
}

export default function FilesPage() {
  const fileInput = useRef<HTMLInputElement>(null)
  const singleUploadInput = useRef<HTMLInputElement>(null)

  const queryClient = useQueryClient()

  const [page, setPage] = useState(0)
  const [search, setSearch] = useState('')
  const [notice, setNotice] = useState('')
  const [availabilityObjectId, setAvailabilityObjectId] = useState<string | null>(null)
  const [sharedObjectId, setSharedObjectId] = useState<string | null>(null)

  const [uploadProgress, setUploadProgress] =
    useState<UploadProgress | null>(null)

  const filesQuery = useObjects(page, 20)

  const singleUploadMutation = useUploadObject()

  const indexingMutation = useCreateAiJob()

  const [liveUploadEvent, setLiveUploadEvent] =
      useState<UploadProgressEvent | null>(null)

  const [realtimeStatus, setRealtimeStatus] =
      useState<'connecting' | 'connected' | 'reconnecting' | 'unavailable' | 'idle'>('idle')

  // ----------------------------------------------------------
  // UPLOAD MUTATION
  // ----------------------------------------------------------

  const uploadMutation = useMutation({
    mutationFn: async (file: File) => {
      let connection:
          Awaited<ReturnType<typeof connectToUploadProgress>> | undefined

      setLiveUploadEvent(null)
      setRealtimeStatus('connecting')

      try {
        return await uploadFileInParts(
            file,
            setUploadProgress,

            async (session) => {
              try {
                connection = await connectToUploadProgress(
                    session.uploadId,

                    (event) => {
                      setLiveUploadEvent(event)
                    },

                    {
                      onConnectionChange: (connected) => {
                        setRealtimeStatus(
                            connected ? 'connected' : 'reconnecting',
                        )
                      },

                      onError: () => {
                        setRealtimeStatus('reconnecting')
                      },
                    },
                )

                setRealtimeStatus('connected')

              } catch {
                // WebSocket is supplementary.
                // Normal HTTP uploading can continue.
                setRealtimeStatus('unavailable')
              }
            },
        )
      } finally {
        if (connection) {
          await connection.disconnect()
        }

        setRealtimeStatus('idle')
      }
    },

    onSuccess: async () => {
      setUploadProgress(null)
      setNotice('File uploaded successfully.')

      await queryClient.invalidateQueries({
        queryKey: objectQueryKey,
      })
    },

    onError: (error) => {
      setUploadProgress(null)
      setNotice(error.message)
    },
  })

  // ----------------------------------------------------------
  // DELETE MUTATION
  // ----------------------------------------------------------

  const deleteMutation = useMutation({
    mutationFn: deleteObject,

    onSuccess: async (_, objectId) => {
      setNotice(
        'Deletion request accepted. The object may remain in recovery processing.',
      )

      await queryClient.invalidateQueries({
        queryKey: objectQueryKey,
      })

      // The object may still exist in DELETING state after HTTP 202.
      console.info('Deletion requested for object:', objectId)
    },

    onError: (error) => {
      setNotice(error.message)
    },
  })

  // ----------------------------------------------------------
  // SEARCH CURRENT PAGE
  // ----------------------------------------------------------

  const filteredObjects = useMemo(() => {
    const objects = filesQuery.data?.content || []

    const query = search.trim().toLowerCase()

    if (!query) return objects

    return objects.filter((object) =>
      object.originalFilename.toLowerCase().includes(query),
    )
  }, [filesQuery.data, search])

  // ----------------------------------------------------------
  // UPLOAD HANDLER
  // ----------------------------------------------------------

  function handleFileSelection(files: FileList | null) {
    if (!files || files.length === 0) return

    const file = files[0]

    if (file.size <= 0) {
      setNotice('Empty files cannot be uploaded.')
      return
    }

    setNotice('')
    setUploadProgress(null)

    uploadMutation.mutate(file)
  }

  // ----------------------------------------------------------
  // ----------------------------------------------------------
  // SINGLE-REQUEST UPLOAD HANDLER
  // ----------------------------------------------------------

  function handleSingleFileSelection(files: FileList | null) {
    if (!files || files.length === 0) return

    const file = files[0]

    if (file.size <= 0) {
      setNotice('Empty files cannot be uploaded.')
      return
    }

    setNotice('')
    setUploadProgress(null)
    setLiveUploadEvent(null)

    singleUploadMutation.mutate(file, {
      onSuccess: (object) => {
        setNotice(
          `"${object.originalFilename}" uploaded successfully.`,
        )
      },

      onError: (error) => {
        setNotice(error.message)
      },
    })
  }
  // DOWNLOAD HANDLER
  // ----------------------------------------------------------

  async function handleDownload(object: ObjectResponse) {
    try {
      setNotice('Preparing download...')

      const result = await downloadObject(object.id)

      const url = URL.createObjectURL(result.blob)

      const anchor = document.createElement('a')

      anchor.href = url
      anchor.download = result.filename || object.originalFilename

      document.body.appendChild(anchor)
      anchor.click()
      anchor.remove()

      URL.revokeObjectURL(url)

      setNotice('Download started.')
    } catch (error) {
      setNotice(
        error instanceof Error
          ? error.message
          : 'Unable to download the file.',
      )
    }
  }

  // ----------------------------------------------------------
  // DELETE HANDLER
  // ----------------------------------------------------------

  function handleIndexDocument(object: ObjectResponse) {
    const extension = object.originalFilename
      .split('.')
      .pop()
      ?.toLowerCase()

    const supportedExtensions = ['pdf', 'txt', 'md']

    if (!supportedExtensions.includes(extension ?? '')) {
      setNotice('Only PDF, TXT and Markdown documents can be indexed.')
      return
    }

    if (object.status !== 'ACTIVE') {
      setNotice('Only active files can be indexed.')
      return
    }

    if (object.sizeBytes <= 0) {
      setNotice('Empty documents cannot be indexed.')
      return
    }

    setNotice('Submitting document indexing job...')

    indexingMutation.mutate(
      {
        jobType: 'DOCUMENT_INDEXING',
        inputObjectId: object.id,
      },
      {
        onSuccess: (job) => {
          setNotice(
            `Indexing job created for "${object.originalFilename}". Job ID: ${job.id}. Track it in AI Activity.`,
          )
        },

        onError: (error) => {
          setNotice(`Could not start document indexing: ${error.message}`)
        },
      },
    )
  }
  function handleDelete(object: ObjectResponse) {
    const confirmed = window.confirm(
      `Delete "${object.originalFilename}"?`,
    )

    if (!confirmed) return

    deleteMutation.mutate(object.id)
  }

  // ----------------------------------------------------------
  // RENDER
  // ----------------------------------------------------------

  return (
    <main className="min-h-screen bg-[#09090b] px-5 py-9 text-zinc-100 sm:px-8">

      <div className="mx-auto max-w-6xl">

        {/* HEADER */}
        <header className="mb-10 flex flex-wrap items-center justify-between gap-4">

          <div>
            <Link
              to="/"
              className="mb-5 inline-flex items-center gap-2 text-sm text-zinc-500 transition hover:text-indigo-400"
            >
              <ArrowLeft size={16} />
              StoreApp
            </Link>

            <h1 className="text-3xl font-semibold tracking-tight">
              My Files
            </h1>

            <p className="mt-2 text-sm text-zinc-500">
              Browse and manage your stored files.
            </p>
          </div>

          <div className="flex gap-2">



            <button
              type="button"
              onClick={() => singleUploadInput.current?.click()}
              disabled={singleUploadMutation.isPending || uploadMutation.isPending}
              className="flex h-10 items-center gap-2 rounded-lg border border-zinc-700 px-4 text-sm font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400 disabled:opacity-50"
            >
              <UploadCloud size={17} />
              Single upload
            </button>
            <button
              type="button"
              onClick={() => fileInput.current?.click()}
              disabled={uploadMutation.isPending || singleUploadMutation.isPending}
              className="flex h-10 items-center gap-2 rounded-lg bg-indigo-600 px-4 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:opacity-50"
            >
              <UploadCloud size={17} />
              Resumable upload
            </button>

          </div>

          <input
            ref={fileInput}
            type="file"
            className="hidden"
            onChange={(event) => {
              handleFileSelection(event.target.files)

              // Allow selecting the same file again.
              event.target.value = ''
            }}
          />
          <input
            ref={singleUploadInput}
            type="file"
            className="hidden"
            onChange={(event) => {
              handleSingleFileSelection(event.target.files)
              event.target.value = ''
            }}
          />

        </header>

        {/* NOTICE */}
        {notice && (
          <div
            role="status"
            className="mb-6 rounded-lg border border-zinc-800 bg-zinc-900 px-4 py-3 text-sm text-zinc-300"
          >
            {notice}
          </div>
        )}

        {sharedObjectId !== null && (
          <SharedLinksDialog
            objectId={sharedObjectId}
            onClose={() => setSharedObjectId(null)}
          />
        )}
        {availabilityObjectId !== null && (
          <AvailabilityDialog
            objectId={availabilityObjectId}
            onClose={() => setAvailabilityObjectId(null)}
          />
        )}

        {singleUploadMutation.isPending && (
          <section className="mb-6 rounded-xl border border-zinc-800 bg-[#111116] p-5">
            <p className="text-sm font-medium text-zinc-200">
              Uploading using a single request
            </p>

            <p className="mt-2 text-xs text-zinc-500">
              The server is receiving and processing the file.
            </p>

            <div className="mt-4 h-1.5 overflow-hidden rounded-full bg-zinc-800">
              <div className="h-full w-1/3 animate-pulse rounded-full bg-indigo-500" />
            </div>
          </section>
        )}
        {/* UPLOAD PROGRESS */}
        {uploadMutation.isPending && uploadProgress && (
          <section className="mb-7 rounded-xl border border-zinc-800 bg-[#111116] p-5">

            <div className="flex items-center justify-between gap-4">
              <p className="text-sm font-medium">
                Uploading file
              </p>

              <p className="text-sm text-indigo-400">
                {uploadProgress.percentage}%
              </p>
            </div>

            <div className="mt-4 h-2 overflow-hidden rounded-full bg-zinc-800">
              <div
                className="h-full rounded-full bg-indigo-500 transition-all duration-200"
                style={{
                  width: `${uploadProgress.percentage}%`,
                }}
              />
            </div>

            <p className="mt-3 text-xs text-zinc-500">
              Part {uploadProgress.uploadedParts} of {uploadProgress.totalParts}
            </p>

          </section>
        )}

        {uploadMutation.isPending && !uploadProgress && (
          <div className="mb-7 rounded-xl border border-zinc-800 bg-[#111116] p-5 text-sm text-zinc-400">
            Initializing upload...
          </div>
        )}

        {/* REAL-TIME DISTRIBUTED STORAGE PROGRESS */}
        {uploadMutation.isPending && (
          <section
            aria-live="polite"
            className="mb-6 rounded-xl border border-zinc-800 bg-[#111116] p-5"
          >
            <div className="flex items-center justify-between gap-4">
              <div>
                <p className="text-sm font-medium text-zinc-200">
                  Distributed storage
                </p>

                <p className="mt-1 text-xs text-zinc-500">
                  Upload and replica distribution progress
                </p>
              </div>

              <span
                className={`rounded-full px-2.5 py-1 text-xs font-medium ${
                  realtimeStatus === 'connected'
                    ? 'bg-emerald-500/10 text-emerald-400'
                    : realtimeStatus === 'unavailable'
                      ? 'bg-amber-500/10 text-amber-400'
                      : 'bg-zinc-800 text-zinc-400'
                }`}
              >
                {realtimeStatus === 'connected'
                  ? 'Live'
                  : realtimeStatus === 'reconnecting'
                    ? 'Reconnecting'
                    : realtimeStatus === 'unavailable'
                      ? 'HTTP fallback'
                      : 'Connecting'}
              </span>
            </div>

            {liveUploadEvent ? (
              <div className="mt-5 border-t border-zinc-800 pt-4">

                <div className="flex items-center justify-between gap-3">
                  <p className="text-sm font-medium text-zinc-300">
                    {liveUploadEvent.message ||
                      liveUploadEvent.eventType.replaceAll('_', ' ')}
                  </p>

                  <span className="shrink-0 text-[10px] text-zinc-600">
                    {new Date(liveUploadEvent.timestamp).toLocaleTimeString()}
                  </span>
                </div>

                {liveUploadEvent.completedParts !== null &&
                  liveUploadEvent.totalParts !== null && (
                    <div className="mt-4">
                      <div className="mb-2 flex justify-between text-xs">
                        <span className="text-zinc-500">
                          Parts received
                        </span>

                        <span className="text-zinc-300">
                          {liveUploadEvent.completedParts} / {liveUploadEvent.totalParts}
                        </span>
                      </div>

                      <div className="h-1.5 overflow-hidden rounded-full bg-zinc-800">
                        <div
                          className="h-full rounded-full bg-indigo-500 transition-all duration-300"
                          style={{
                            width: `${
                              liveUploadEvent.totalParts > 0
                                ? Math.min(
                                    100,
                                    (liveUploadEvent.completedParts /
                                      liveUploadEvent.totalParts) * 100,
                                  )
                                : 0
                            }%`,
                          }}
                        />
                      </div>
                    </div>
                  )}

                {liveUploadEvent.successfulReplicas !== null &&
                  liveUploadEvent.requiredReplicas !== null && (
                    <div className="mt-4 flex items-center justify-between text-xs">
                      <span className="text-zinc-500">
                        Successful replicas
                      </span>

                      <span className="font-medium text-indigo-400">
                        {liveUploadEvent.successfulReplicas} / {liveUploadEvent.requiredReplicas}
                      </span>
                    </div>
                  )}

                <p className="mt-4 text-[10px] font-medium uppercase tracking-wider text-zinc-600">
                  {liveUploadEvent.eventType.replaceAll('_', ' ')}
                </p>

              </div>
            ) : (
              <p className="mt-5 border-t border-zinc-800 pt-4 text-xs text-zinc-500">
                Waiting for storage progress events...
              </p>
            )}

          </section>
        )}
{/* SEARCH */}
        <div className="mb-6 flex flex-wrap items-center justify-between gap-4">

          <div className="relative w-full max-w-sm">
            <Search
              size={17}
              className="absolute left-3.5 top-1/2 -translate-y-1/2 text-zinc-500"
            />

            <input
              type="search"
              value={search}
              onChange={(event) => setSearch(event.target.value)}
              placeholder="Search files on this page..."
              className="h-10 w-full rounded-lg border border-zinc-800 bg-[#111116] pl-10 pr-3 text-sm outline-none transition placeholder:text-zinc-600 focus:border-indigo-500"
            />
          </div>

          <p className="text-xs text-zinc-500">
            {filesQuery.data
              ? `${filesQuery.data.totalElements} stored files`
              : 'Loading files...'}
          </p>

        </div>

        {/* CONTENT */}
        <section className="overflow-hidden rounded-xl border border-zinc-800 bg-[#111116]">

          {filesQuery.isPending && (
            <div className="p-10 text-center text-sm text-zinc-500">
              Loading files...
            </div>
          )}

          {filesQuery.isError && (
            <div className="p-10 text-center">

              <FolderOpen
                size={30}
                className="mx-auto text-zinc-600"
              />

              <p className="mt-4 text-sm font-medium text-zinc-300">
                Unable to load files
              </p>

              <p className="mt-2 text-sm text-zinc-500">
                {filesQuery.error.message}
              </p>

              <button
                type="button"
                onClick={() => filesQuery.refetch()}
                className="mt-5 rounded-lg bg-indigo-600 px-4 py-2 text-sm font-semibold text-white hover:bg-indigo-500"
              >
                Try again
              </button>

            </div>
          )}

          {filesQuery.isSuccess && filteredObjects.length === 0 && (
            <div className="p-12 text-center">

              <FolderOpen
                size={32}
                className="mx-auto text-zinc-600"
              />

              <p className="mt-4 text-sm font-medium text-zinc-300">
                {search ? 'No matching files' : 'No files yet'}
              </p>

              <p className="mt-2 text-sm text-zinc-500">
                {search
                  ? 'Try another filename.'
                  : 'Upload a file to get started.'}
              </p>

            </div>
          )}

          {filteredObjects.length > 0 && (
            <div className="overflow-x-auto">

              <table className="w-full min-w-[650px] text-left">

                <thead>
                  <tr className="border-b border-zinc-800 text-xs font-medium uppercase tracking-wide text-zinc-500">
                    <th className="px-5 py-4">Name</th>
                    <th className="px-5 py-4">Size</th>
                    <th className="px-5 py-4">Status</th>
                    <th className="px-5 py-4">Created</th>
                    <th className="px-5 py-4 text-right">Actions</th>
                  </tr>
                </thead>

                <tbody>

                  {filteredObjects.map((object) => {
                    const Icon = getFileIcon(object.contentType)
                    const extension = object.originalFilename
                      .split('.')
                      .pop()
                      ?.toLowerCase()

                    const canIndexDocument = ['pdf', 'txt', 'md'].includes(
                      extension ?? '',
                    )


                    return (
                      <tr
                        key={object.id}
                        className="border-b border-zinc-800/70 transition hover:bg-white/[0.02]"
                      >

                        <td className="px-5 py-4">

                          <div className="flex max-w-[300px] items-center gap-3">

                            <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-indigo-500/10 text-indigo-400">
                              <Icon size={18} />
                            </div>

                            <div className="min-w-0">
                              <p className="truncate text-sm font-medium text-zinc-200">
                                {object.originalFilename}
                              </p>

                              <p className="mt-1 truncate text-xs text-zinc-600">
                                {object.contentType}
                              </p>
                            </div>

                          </div>

                        </td>

                        <td className="whitespace-nowrap px-5 py-4 text-sm text-zinc-400">
                          {formatFileSize(object.sizeBytes)}
                        </td>

                        <td className="whitespace-nowrap px-5 py-4">

                          <span
                            className={`rounded-md px-2 py-1 text-xs font-medium ${
                              object.status === 'ACTIVE'
                                ? 'bg-emerald-500/10 text-emerald-400'
                                : 'bg-amber-500/10 text-amber-400'
                            }`}
                          >
                            {object.status}
                          </span>

                        </td>

                        <td className="whitespace-nowrap px-5 py-4 text-xs text-zinc-500">
                          {formatDate(object.createdAt)}
                        </td>

                        <td className="px-5 py-4">

                          <div className="flex justify-end gap-1">
                            <button
                              type="button"
                              title="Manage shared links"
                              aria-label={`Manage shared links for ${object.originalFilename}`}
                              onClick={() => setSharedObjectId(object.id)}
                              disabled={object.status !== 'ACTIVE'}
                              className="rounded-lg p-2 text-zinc-400 transition hover:bg-indigo-500/10 hover:text-indigo-400 disabled:cursor-not-allowed disabled:opacity-30"
                            >
                              <Link2 size={17} />
                            </button>


                            {canIndexDocument && (
                              <button
                                type="button"
                                title="Index document"
                                aria-label={`Index ${object.originalFilename}`}
                                onClick={() => handleIndexDocument(object)}
                                disabled={
                                  object.status !== 'ACTIVE' ||
                                  indexingMutation.isPending
                                }
                                className="rounded-lg p-2 text-zinc-400 transition hover:bg-indigo-500/10 hover:text-indigo-400 disabled:cursor-not-allowed disabled:opacity-30"
                              >
                                <FileText size={17} />
                              </button>
                            )}
                            <button
                              type="button"
                              title="Download"
                              aria-label={`Download ${object.originalFilename}`}
                              onClick={() => handleDownload(object)}
                              disabled={object.status !== 'ACTIVE'}
                              className="rounded-lg p-2 text-zinc-400 transition hover:bg-indigo-500/10 hover:text-indigo-400 disabled:cursor-not-allowed disabled:opacity-30"
                            >
                              <Download size={17} />
                            </button>

                            <button
                              type="button"
                              title="Availability"
                              aria-label={`Check availability of ${object.originalFilename}`}
                              onClick={() => setAvailabilityObjectId(object.id)}
                              className="rounded-lg p-2 text-zinc-400 transition hover:bg-indigo-500/10 hover:text-indigo-400"
                            >
                              <Activity size={17} />
                            </button>
                            <button
                              type="button"
                              title="Delete"
                              aria-label={`Delete ${object.originalFilename}`}
                              onClick={() => handleDelete(object)}
                              disabled={deleteMutation.isPending}
                              className="rounded-lg p-2 text-zinc-400 transition hover:bg-red-500/10 hover:text-red-400 disabled:opacity-30"
                            >
                              <Trash2 size={17} />
                            </button>

                          </div>

                        </td>

                      </tr>
                    )
                  })}

                </tbody>

              </table>

            </div>
          )}

        </section>

        {/* PAGINATION */}
        {filesQuery.data && filesQuery.data.totalPages > 1 && (
          <div className="mt-5 flex items-center justify-between">

            <p className="text-xs text-zinc-500">
              Page {filesQuery.data.page + 1} of {filesQuery.data.totalPages}
            </p>

            <div className="flex gap-2">

              <button
                type="button"
                onClick={() => setPage((current) => current - 1)}
                disabled={filesQuery.data.first || filesQuery.isFetching}
                className="rounded-lg border border-zinc-800 px-4 py-2 text-sm text-zinc-300 transition hover:bg-zinc-900 disabled:opacity-30"
              >
                Previous
              </button>

              <button
                type="button"
                onClick={() => setPage((current) => current + 1)}
                disabled={filesQuery.data.last || filesQuery.isFetching}
                className="rounded-lg border border-zinc-800 px-4 py-2 text-sm text-zinc-300 transition hover:bg-zinc-900 disabled:opacity-30"
              >
                Next
              </button>

            </div>

          </div>
        )}

      </div>
    </main>
  )
}


