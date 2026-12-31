import { useState, type FormEvent } from 'react'

import {
  Download,
  FileText,
  Image as ImageIcon,
  LoaderCircle,
  Search,
  Sparkles,
} from 'lucide-react'

import { downloadObject } from '../../../lib/api/objects'

import {
  useImageSearch,
  useRagRetrieval,
} from '../hooks/useRagSearch'

import type {
  DocumentSourceType,
  ImageSearchResult,
  RagRetrievedChunk,
} from '../types/ai'

type SearchMode = 'documents' | 'images'

type SourceFilter = DocumentSourceType | 'ALL'

// ------------------------------------------------------------
// HELPERS
// ------------------------------------------------------------

function formatBytes(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`
  }

  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }

  if (bytes < 1024 * 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  }

  return `${(bytes / (1024 * 1024 * 1024)).toFixed(1)} GB`
}

function formatScore(score: number): string {
  return Number.isFinite(score) ? score.toFixed(4) : 'N/A'
}

// ------------------------------------------------------------
// DOCUMENT RESULT
// ------------------------------------------------------------

function DocumentResult({ result }: { result: RagRetrievedChunk }) {
  return (
    <article className="rounded-xl border border-white/8 bg-[#111116] p-5">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex min-w-0 items-center gap-3">
          <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-indigo-500/10 text-indigo-400">
            <FileText size={19} />
          </div>

          <div className="min-w-0">
            <h3 className="truncate text-sm font-medium text-zinc-200">
              {result.filename || 'Untitled file'}
            </h3>

            <p className="mt-1 text-xs text-zinc-500">
              {result.sourceType || 'Unknown source'}
              {result.chunkIndex !== null
                ? ` · Chunk ${result.chunkIndex}`
                : ''}
            </p>
          </div>
        </div>

        <span className="shrink-0 rounded-md border border-white/8 px-2.5 py-1 text-xs text-zinc-400">
          Score: {formatScore(result.score)}
        </span>
      </div>

      <div className="mt-4 whitespace-pre-wrap break-words text-sm leading-7 text-zinc-400">
        {result.text}
      </div>
    </article>
  )
}

// ------------------------------------------------------------
// IMAGE RESULT
// ------------------------------------------------------------

function ImageResultCard({
  result,
  downloading,
  onDownload,
}: {
  result: ImageSearchResult
  downloading: boolean
  onDownload: () => void
}) {
  return (
    <article className="flex flex-col justify-between rounded-xl border border-white/8 bg-[#111116] p-5 sm:flex-row sm:items-center sm:gap-5">
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-lg bg-indigo-500/10 text-indigo-400">
          <ImageIcon size={20} />
        </div>

        <div className="min-w-0">
          <h3 className="truncate text-sm font-medium text-zinc-200">
            {result.originalFilename}
          </h3>

          <p className="mt-1 text-xs text-zinc-500">
            {result.contentType} · {formatBytes(result.sizeBytes)}
          </p>

          <p className="mt-1 text-xs text-zinc-500">
            Similarity score: {formatScore(result.similarityScore)}
          </p>
        </div>
      </div>

      <button
        type="button"
        onClick={onDownload}
        disabled={downloading}
        className="mt-4 inline-flex shrink-0 items-center justify-center gap-2 rounded-lg border border-white/10 px-4 py-2 text-sm text-zinc-300 transition hover:border-indigo-400/40 hover:bg-indigo-500/10 hover:text-white disabled:cursor-not-allowed disabled:opacity-50 sm:mt-0"
      >
        {downloading ? (
          <LoaderCircle size={15} className="animate-spin" />
        ) : (
          <Download size={15} />
        )}

        {downloading ? 'Downloading...' : 'Download original'}
      </button>
    </article>
  )
}

// ------------------------------------------------------------
// MAIN PAGE
// ------------------------------------------------------------

export default function RagSearchPage() {
  const [mode, setMode] = useState<SearchMode>('documents')
  const [query, setQuery] = useState('')
  const [topK, setTopK] = useState(5)
  const [sourceFilter, setSourceFilter] = useState<SourceFilter>('ALL')
  const [downloadingId, setDownloadingId] = useState<string | null>(null)
  const [downloadError, setDownloadError] = useState<string | null>(null)

  const documentSearch = useRagRetrieval()
  const imageSearch = useImageSearch()

  const isSearching =
    documentSearch.isPending || imageSearch.isPending

  const handleModeChange = (nextMode: SearchMode) => {
    setMode(nextMode)
    setTopK(nextMode === 'documents' ? 5 : 10)

    documentSearch.reset()
    imageSearch.reset()

    setDownloadError(null)
  }

  const handleSearch = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()

    const normalizedQuery = query.trim()

    if (!normalizedQuery || isSearching) {
      return
    }

    setDownloadError(null)

    if (mode === 'documents') {
      documentSearch.mutate({
        query: normalizedQuery,
        topK,
        ...(sourceFilter !== 'ALL'
          ? { sourceType: sourceFilter }
          : {}),
      })
    } else {
      imageSearch.mutate({
        query: normalizedQuery,
        topK,
      })
    }
  }

  const handleDownload = async (result: ImageSearchResult) => {
    setDownloadingId(result.objectId)
    setDownloadError(null)

    try {
      const { blob, filename } = await downloadObject(result.objectId)

      const objectUrl = URL.createObjectURL(blob)
      const anchor = document.createElement('a')

      anchor.href = objectUrl
      anchor.download = filename || result.originalFilename
      document.body.appendChild(anchor)
      anchor.click()
      anchor.remove()

      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
    } catch (error) {
      setDownloadError(
        error instanceof Error
          ? error.message
          : 'Unable to download this image.',
      )
    } finally {
      setDownloadingId(null)
    }
  }

  const activeError =
    mode === 'documents'
      ? documentSearch.error
      : imageSearch.error

  const documentResults = documentSearch.data?.results ?? []
  const imageResults = imageSearch.data?.results ?? []

  const hasSearched =
    mode === 'documents'
      ? documentSearch.data !== undefined
      : imageSearch.data !== undefined

  return (
    <main className="min-h-screen bg-[#09090b] px-5 py-10 text-zinc-100 sm:px-8">
      <div className="mx-auto max-w-5xl">
        <header>
          <div className="flex items-center gap-2 text-sm text-indigo-400">
            <Sparkles size={16} />
            <span>AI Search</span>
          </div>

          <h1 className="mt-3 text-3xl font-semibold tracking-tight text-white">
            Search your knowledge
          </h1>

          <p className="mt-2 max-w-2xl text-sm leading-6 text-zinc-500">
            Find relevant information across your indexed documents
            and images using natural-language queries.
          </p>
        </header>

        {/* SEARCH MODE */}

        <div className="mt-9 flex gap-2 border-b border-white/8">
          <button
            type="button"
            onClick={() => handleModeChange('documents')}
            className={`inline-flex items-center gap-2 border-b-2 px-4 py-3 text-sm transition ${
              mode === 'documents'
                ? 'border-indigo-400 text-white'
                : 'border-transparent text-zinc-500 hover:text-zinc-300'
            }`}
          >
            <FileText size={16} />
            Documents
          </button>

          <button
            type="button"
            onClick={() => handleModeChange('images')}
            className={`inline-flex items-center gap-2 border-b-2 px-4 py-3 text-sm transition ${
              mode === 'images'
                ? 'border-indigo-400 text-white'
                : 'border-transparent text-zinc-500 hover:text-zinc-300'
            }`}
          >
            <ImageIcon size={16} />
            Images
          </button>
        </div>

        {/* SEARCH FORM */}

        <form
          onSubmit={handleSearch}
          className="mt-6 rounded-xl border border-white/8 bg-[#111116] p-4 sm:p-5"
        >
          <label
            htmlFor="rag-query"
            className="mb-3 block text-sm font-medium text-zinc-300"
          >
            What are you looking for?
          </label>

          <div className="flex flex-col gap-3 sm:flex-row">
            <div className="relative min-w-0 flex-1">
              <Search
                size={17}
                className="absolute left-3.5 top-1/2 -translate-y-1/2 text-zinc-500"
              />

              <input
                id="rag-query"
                type="text"
                value={query}
                onChange={(event) => setQuery(event.target.value)}
                maxLength={8000}
                placeholder={
                  mode === 'documents'
                    ? 'Search your indexed documents...'
                    : 'Describe the image you are looking for...'
                }
                className="h-12 w-full rounded-lg border border-white/10 bg-[#09090b] pl-10 pr-4 text-sm text-white outline-none transition placeholder:text-zinc-600 focus:border-indigo-400/60"
              />
            </div>

            <button
              type="submit"
              disabled={!query.trim() || isSearching}
              className="inline-flex h-12 shrink-0 items-center justify-center gap-2 rounded-lg bg-indigo-500 px-6 text-sm font-medium text-white transition hover:bg-indigo-400 disabled:cursor-not-allowed disabled:opacity-50"
            >
              {isSearching ? (
                <LoaderCircle size={16} className="animate-spin" />
              ) : (
                <Search size={16} />
              )}

              {isSearching ? 'Searching...' : 'Search'}
            </button>
          </div>

          <div className="mt-4 flex flex-wrap items-center gap-4">
            <label className="flex items-center gap-2 text-xs text-zinc-500">
              Results

              <select
                value={topK}
                onChange={(event) => setTopK(Number(event.target.value))}
                className="rounded-md border border-white/10 bg-[#09090b] px-2.5 py-1.5 text-xs text-zinc-300 outline-none focus:border-indigo-400/60"
              >
                {[5, 10, 20, 50, 100].map((value) => (
                  <option key={value} value={value}>
                    {value}
                  </option>
                ))}
              </select>
            </label>

            {mode === 'documents' && (
              <label className="flex items-center gap-2 text-xs text-zinc-500">
                Source

                <select
                  value={sourceFilter}
                  onChange={(event) =>
                    setSourceFilter(event.target.value as SourceFilter)
                  }
                  className="rounded-md border border-white/10 bg-[#09090b] px-2.5 py-1.5 text-xs text-zinc-300 outline-none focus:border-indigo-400/60"
                >
                  <option value="ALL">All sources</option>
                  <option value="DOCUMENT">Documents</option>
                  <option value="IMAGE">Images</option>
                </select>
              </label>
            )}
          </div>
        </form>

        {/* ERRORS */}

        {activeError && (
          <div
            role="alert"
            className="mt-5 rounded-lg border border-red-500/20 bg-red-500/5 px-4 py-3 text-sm text-red-300"
          >
            {activeError.message}
          </div>
        )}

        {downloadError && (
          <div
            role="alert"
            className="mt-3 rounded-lg border border-red-500/20 bg-red-500/5 px-4 py-3 text-sm text-red-300"
          >
            {downloadError}
          </div>
        )}

        {/* DOCUMENT RESULTS */}

        {mode === 'documents' && documentSearch.data && (
          <section className="mt-8">
            <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
              <h2 className="text-sm font-medium text-zinc-200">
                Retrieved document chunks
              </h2>

              <span className="text-xs text-zinc-500">
                {documentResults.length} results
                {documentSearch.data.cacheHit ? ' · Cached' : ''}
              </span>
            </div>

            {documentResults.length > 0 ? (
              <div className="space-y-3">
                {documentResults.map((result) => (
                  <DocumentResult
                    key={result.id}
                    result={result}
                  />
                ))}
              </div>
            ) : (
              <div className="rounded-xl border border-white/8 bg-[#111116] px-5 py-12 text-center">
                <FileText
                  size={25}
                  className="mx-auto text-zinc-600"
                />

                <p className="mt-3 text-sm text-zinc-400">
                  No matching document chunks were found.
                </p>
              </div>
            )}
          </section>
        )}

        {/* IMAGE RESULTS */}

        {mode === 'images' && imageSearch.data && (
          <section className="mt-8">
            <div className="mb-4 flex items-center justify-between gap-2">
              <h2 className="text-sm font-medium text-zinc-200">
                Matching images
              </h2>

              <span className="text-xs text-zinc-500">
                {imageResults.length} results
              </span>
            </div>

            {imageResults.length > 0 ? (
              <div className="space-y-3">
                {imageResults.map((result) => (
                  <ImageResultCard
                    key={result.objectId}
                    result={result}
                    downloading={downloadingId === result.objectId}
                    onDownload={() => handleDownload(result)}
                  />
                ))}
              </div>
            ) : (
              <div className="rounded-xl border border-white/8 bg-[#111116] px-5 py-12 text-center">
                <ImageIcon
                  size={25}
                  className="mx-auto text-zinc-600"
                />

                <p className="mt-3 text-sm text-zinc-400">
                  No matching images were found.
                </p>
              </div>
            )}
          </section>
        )}

        {/* INITIAL STATE */}

        {!hasSearched && !activeError && (
          <div className="mt-12 py-10 text-center">
            <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl border border-white/8 bg-[#111116] text-zinc-500">
              {mode === 'documents' ? (
                <FileText size={21} />
              ) : (
                <ImageIcon size={21} />
              )}
            </div>

            <h2 className="mt-4 text-sm font-medium text-zinc-300">
              Ready to search
            </h2>

            <p className="mt-2 text-xs text-zinc-500">
              Enter a query above to explore your indexed{' '}
              {mode === 'documents' ? 'documents' : 'images'}.
            </p>
          </div>
        )}
      </div>
    </main>
  )
}