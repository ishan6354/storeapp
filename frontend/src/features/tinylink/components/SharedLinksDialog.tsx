import { useState, type FormEvent } from 'react'

import {
  Check,
  Copy,
  ExternalLink,
  Link2,
  LoaderCircle,
  Plus,
  ShieldCheck,
  Trash2,
  X,
} from 'lucide-react'

import { API_BASE_URL } from '../../../lib/api/client'

import {
  useCreateSharedLink,
  useRevokeSharedLink,
  useSharedLinks,
} from '../hooks/useSharedLinks'

import type {
  SharedLinkResponse,
} from '../types/tinylink'

// ------------------------------------------------------------
// HELPERS
// ------------------------------------------------------------

function formatDate(value: string | null): string {
  if (!value) return 'Never'

  const date = new Date(value)

  if (Number.isNaN(date.getTime())) {
    return 'Unknown'
  }

  return new Intl.DateTimeFormat(undefined, {
    dateStyle: 'medium',
    timeStyle: 'short',
  }).format(date)
}

function getAbsoluteShareUrl(link: SharedLinkResponse): string {
  return new URL(link.shareUrl, API_BASE_URL).toString()
}

function getLinkStatus(link: SharedLinkResponse): 'ACTIVE' | 'EXPIRED' | 'REVOKED' {
  if (link.revokedAt) return 'REVOKED'

  if (
    link.expiresAt &&
    new Date(link.expiresAt).getTime() <= Date.now()
  ) {
    return 'EXPIRED'
  }

  return 'ACTIVE'
}

// ------------------------------------------------------------
// SHARING LINK CARD
// ------------------------------------------------------------

function SharedLinkCard({
  link,
  onRevoke,
  revoking,
}: {
  link: SharedLinkResponse
  onRevoke: () => void
  revoking: boolean
}) {
  const [copied, setCopied] = useState(false)
  const [copyError, setCopyError] = useState('')

  const status = getLinkStatus(link)
  const absoluteUrl = getAbsoluteShareUrl(link)

  async function handleCopy() {
    setCopyError('')

    try {
      if (!navigator.clipboard) {
        throw new Error('Clipboard access is unavailable.')
      }

      await navigator.clipboard.writeText(absoluteUrl)

      setCopied(true)

      window.setTimeout(() => {
        setCopied(false)
      }, 2000)
    } catch {
      setCopyError('Select the link below and copy it manually.')
    }
  }

  const statusClasses = {
    ACTIVE: 'bg-emerald-500/10 text-emerald-400',
    EXPIRED: 'bg-amber-500/10 text-amber-400',
    REVOKED: 'bg-red-500/10 text-red-400',
  }

  return (
    <article className="rounded-xl border border-zinc-800 bg-[#09090b] p-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2">
          <Link2 size={16} className="text-indigo-400" />

          <span className="text-sm font-medium text-zinc-200">
            /{link.shortCode}
          </span>
        </div>

        <span
          className={`rounded-md px-2 py-1 text-[11px] font-medium ${statusClasses[status]}`}
        >
          {status}
        </span>
      </div>

      <div className="mt-4">
        <label
          htmlFor={`share-url-${link.id}`}
          className="mb-2 block text-xs text-zinc-500"
        >
          Public sharing URL
        </label>

        <input
          id={`share-url-${link.id}`}
          readOnly
          value={absoluteUrl}
          onFocus={(event) => event.currentTarget.select()}
          className="h-10 w-full rounded-lg border border-zinc-800 bg-[#111116] px-3 text-xs text-zinc-300 outline-none focus:border-indigo-500/50"
        />
      </div>

      <div className="mt-4 grid grid-cols-1 gap-2 text-xs text-zinc-500 sm:grid-cols-2">
        <p>Created: {formatDate(link.createdAt)}</p>
        <p>Expires: {formatDate(link.expiresAt)}</p>
      </div>

      {copyError && (
        <p role="status" className="mt-3 text-xs text-amber-400">
          {copyError}
        </p>
      )}

      <div className="mt-4 flex flex-wrap justify-end gap-2">
        <button
          type="button"
          onClick={handleCopy}
          className="inline-flex h-9 items-center gap-2 rounded-lg border border-zinc-700 px-3 text-xs font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400"
        >
          {copied ? <Check size={14} /> : <Copy size={14} />}
          {copied ? 'Copied' : 'Copy link'}
        </button>

        <a
          href={absoluteUrl}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex h-9 items-center gap-2 rounded-lg border border-zinc-700 px-3 text-xs font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400"
        >
          <ExternalLink size={14} />
          Open
        </a>

        {status === 'ACTIVE' && (
          <button
            type="button"
            onClick={onRevoke}
            disabled={revoking}
            className="inline-flex h-9 items-center gap-2 rounded-lg border border-red-900/50 px-3 text-xs font-medium text-red-400 transition hover:bg-red-500/10 disabled:opacity-40"
          >
            {revoking ? (
              <LoaderCircle size={14} className="animate-spin" />
            ) : (
              <Trash2 size={14} />
            )}

            Revoke
          </button>
        )}
      </div>
    </article>
  )
}

// ------------------------------------------------------------
// MAIN DIALOG
// ------------------------------------------------------------

export default function SharedLinksDialog({
  objectId,
  filename,
  onClose,
}: {
  objectId: string
  filename: string
  onClose: () => void
}) {
  const [expiresAt, setExpiresAt] = useState('')
  const [formError, setFormError] = useState('')

  const linksQuery = useSharedLinks(objectId)
  const createMutation = useCreateSharedLink(objectId)
  const revokeMutation = useRevokeSharedLink(objectId)

  const links = linksQuery.data ?? []

  function handleCreate(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()

    setFormError('')

    let expiration: string | undefined

    if (expiresAt) {
      const date = new Date(expiresAt)

      if (
        Number.isNaN(date.getTime()) ||
        date.getTime() <= Date.now()
      ) {
        setFormError('Expiration must be a valid future date.')
        return
      }

      expiration = date.toISOString()
    }

    createMutation.mutate(
      expiration ? { expiresAt: expiration } : {},
      {
        onSuccess: () => {
          setExpiresAt('')
        },
      },
    )
  }

  function handleRevoke(linkId: string) {
    const confirmed = window.confirm(
      'Revoke this sharing link? Anyone using it will lose access.',
    )

    if (!confirmed) return

    revokeMutation.mutate(linkId)
  }

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center overflow-y-auto bg-black/75 p-4"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          onClose()
        }
      }}
    >
      <section
        role="dialog"
        aria-modal="true"
        aria-labelledby="shared-links-title"
        className="my-auto w-full max-w-2xl rounded-2xl border border-zinc-800 bg-[#111116] p-5 shadow-2xl sm:p-6"
      >
        <header className="flex items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-2 text-indigo-400">
              <Link2 size={17} />
              <span className="text-xs font-medium">
                TinyLink
              </span>
            </div>

            <h2
              id="shared-links-title"
              className="mt-2 text-xl font-semibold text-white"
            >
              Share file
            </h2>

            <p className="mt-1 break-all text-sm text-zinc-500">
              {filename}
            </p>
          </div>

          <button
            type="button"
            onClick={onClose}
            aria-label="Close sharing dialog"
            className="rounded-lg p-2 text-zinc-400 transition hover:bg-zinc-800 hover:text-white"
          >
            <X size={19} />
          </button>
        </header>

        {/* CREATE LINK */}

        <form
          onSubmit={handleCreate}
          className="mt-6 rounded-xl border border-zinc-800 bg-[#09090b] p-4"
        >
          <div className="flex items-center gap-2">
            <ShieldCheck size={17} className="text-indigo-400" />

            <h3 className="text-sm font-medium text-zinc-200">
              Create public link
            </h3>
          </div>

          <label
            htmlFor="share-expiration"
            className="mt-4 block text-xs text-zinc-500"
          >
            Expiration (optional)
          </label>

          <input
            id="share-expiration"
            type="datetime-local"
            value={expiresAt}
            onChange={(event) => setExpiresAt(event.target.value)}
            className="mt-2 h-11 w-full rounded-lg border border-zinc-800 bg-[#111116] px-3 text-sm text-zinc-300 outline-none focus:border-indigo-500/50"
          />

          <p className="mt-2 text-xs text-zinc-600">
            Leave empty for a link without automatic expiration.
          </p>

          {formError && (
            <p role="alert" className="mt-3 text-xs text-red-400">
              {formError}
            </p>
          )}

          {createMutation.isError && (
            <p role="alert" className="mt-3 text-xs text-red-400">
              {createMutation.error.message}
            </p>
          )}

          <button
            type="submit"
            disabled={createMutation.isPending}
            className="mt-4 inline-flex h-10 w-full items-center justify-center gap-2 rounded-lg bg-indigo-600 px-4 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:cursor-not-allowed disabled:opacity-50"
          >
            {createMutation.isPending ? (
              <LoaderCircle size={16} className="animate-spin" />
            ) : (
              <Plus size={16} />
            )}

            {createMutation.isPending
              ? 'Creating link...'
              : 'Create sharing link'}
          </button>
        </form>

        {/* EXISTING LINKS */}

        <div className="mt-7">
          <div className="mb-4 flex items-center justify-between">
            <h3 className="text-sm font-semibold text-zinc-200">
              Existing links
            </h3>

            <span className="text-xs text-zinc-500">
              {links.length} links
            </span>
          </div>

          {linksQuery.isPending && (
            <div className="py-8 text-center text-sm text-zinc-500">
              Loading sharing links...
            </div>
          )}

          {linksQuery.isError && (
            <div className="rounded-lg border border-red-900/50 bg-red-950/20 p-4">
              <p className="text-sm text-red-400">
                {linksQuery.error.message}
              </p>

              <button
                type="button"
                onClick={() => void linksQuery.refetch()}
                className="mt-3 text-xs text-zinc-300 underline"
              >
                Try again
              </button>
            </div>
          )}

          {revokeMutation.isError && (
            <p role="alert" className="mb-3 text-xs text-red-400">
              {revokeMutation.error.message}
            </p>
          )}

          {linksQuery.isSuccess && links.length === 0 && (
            <div className="rounded-xl border border-zinc-800 bg-[#09090b] px-5 py-9 text-center">
              <Link2 size={24} className="mx-auto text-zinc-600" />

              <p className="mt-3 text-sm text-zinc-300">
                No sharing links yet
              </p>

              <p className="mt-1 text-xs text-zinc-500">
                Create a link to share this file.
              </p>
            </div>
          )}

          <div className="max-h-80 space-y-3 overflow-y-auto">
            {links.map((link) => (
              <SharedLinkCard
                key={link.id}
                link={link}
                onRevoke={() => handleRevoke(link.id)}
                revoking={
                  revokeMutation.isPending &&
                  revokeMutation.variables === link.id
                }
              />
            ))}
          </div>
        </div>
      </section>
    </div>
  )
}