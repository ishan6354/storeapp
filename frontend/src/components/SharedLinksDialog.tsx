import { useState } from 'react'

import {
  Copy,
  ExternalLink,
  Link2,
  Plus,
  Trash2,
  X,
} from 'lucide-react'

import { API_BASE_URL } from '../lib/api/client'

import {
  useCreateSharedLink,
  useRevokeSharedLink,
  useSharedLinks,
} from '../features/tinylink/hooks/useSharedLinks'

import type {
  SharedLinkResponse,
} from '../features/tinylink/types/tinylink'

interface SharedLinksDialogProps {
  objectId: string
  onClose: () => void
}

function formatDate(value: string | null): string {
  if (!value) return 'Never'

  const date = new Date(value)

  if (Number.isNaN(date.getTime())) return 'Unknown'

  return new Intl.DateTimeFormat(undefined, {
    dateStyle: 'medium',
    timeStyle: 'short',
  }).format(date)
}

function getAbsoluteShareUrl(link: SharedLinkResponse): string {
  return new URL(link.shareUrl, API_BASE_URL).toString()
}

function getLinkStatus(link: SharedLinkResponse) {
  if (link.revokedAt) return 'REVOKED'

  if (
    link.expiresAt &&
    new Date(link.expiresAt).getTime() <= Date.now()
  ) {
    return 'EXPIRED'
  }

  return 'ACTIVE'
}

function statusClass(status: string): string {
  switch (status) {
    case 'ACTIVE':
      return 'bg-emerald-500/10 text-emerald-400'

    case 'EXPIRED':
      return 'bg-amber-500/10 text-amber-400'

    default:
      return 'bg-zinc-500/10 text-zinc-400'
  }
}

export default function SharedLinksDialog({
  objectId,
  onClose,
}: SharedLinksDialogProps) {
  const [expiresAt, setExpiresAt] = useState('')
  const [copiedLinkId, setCopiedLinkId] = useState<string | null>(null)
  const [localError, setLocalError] = useState('')

  const linksQuery = useSharedLinks(objectId)
  const createMutation = useCreateSharedLink(objectId)
  const revokeMutation = useRevokeSharedLink(objectId)

  function handleCreate(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setLocalError('')

    let expiration: string | null = null

    if (expiresAt) {
      const date = new Date(expiresAt)

      if (Number.isNaN(date.getTime()) || date.getTime() <= Date.now()) {
        setLocalError('Choose an expiration date in the future.')
        return
      }

      expiration = date.toISOString()
    }

    createMutation.mutate(
      { expiresAt: expiration },
      {
        onSuccess: () => {
          setExpiresAt('')
        },
      },
    )
  }

  async function handleCopy(link: SharedLinkResponse) {
    try {
      await navigator.clipboard.writeText(getAbsoluteShareUrl(link))
      setCopiedLinkId(link.id)
      setLocalError('')
    } catch {
      setLocalError(
        'Could not access the clipboard. Open the link and copy it from the address bar.',
      )
    }
  }

  function handleRevoke(link: SharedLinkResponse) {
    const confirmed = window.confirm(
      'Revoke this shared link? Anyone using it will lose access.',
    )

    if (confirmed) {
      revokeMutation.mutate(link.id)
    }
  }

  const links = linksQuery.data ?? []

  return (
    <div
      className="fixed inset-0 z-[70] flex items-center justify-center overflow-y-auto bg-black/70 p-4 backdrop-blur-sm"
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
        className="my-auto w-full max-w-2xl rounded-2xl border border-zinc-800 bg-[#111116] shadow-2xl shadow-black/40"
      >
        <header className="flex items-center justify-between border-b border-zinc-800 px-6 py-5">
          <div className="flex items-center gap-3">
            <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-indigo-500/10 text-indigo-400">
              <Link2 size={19} />
            </div>

            <div>
              <h2
                id="shared-links-title"
                className="font-semibold text-zinc-100"
              >
                Shared links
              </h2>

              <p className="mt-1 text-xs text-zinc-500">
                Manage access to this file.
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={onClose}
            aria-label="Close shared links"
            className="rounded-lg p-2 text-zinc-500 transition hover:bg-white/[0.06] hover:text-white"
          >
            <X size={18} />
          </button>
        </header>

        <div className="space-y-6 p-6">
          <form
            onSubmit={handleCreate}
            className="rounded-xl border border-zinc-800 bg-[#09090b] p-4"
          >
            <h3 className="text-sm font-semibold text-zinc-200">
              Create a shared link
            </h3>

            <label
              htmlFor="share-expiration"
              className="mt-4 block text-xs text-zinc-500"
            >
              Expiration date (optional)
            </label>

            <div className="mt-2 flex flex-col gap-3 sm:flex-row">
              <input
                id="share-expiration"
                type="datetime-local"
                value={expiresAt}
                onChange={(event) => setExpiresAt(event.target.value)}
                className="min-w-0 flex-1 rounded-lg border border-zinc-800 bg-[#111116] px-3 py-2.5 text-sm text-zinc-300 outline-none focus:border-indigo-500"
              />

              <button
                type="submit"
                disabled={createMutation.isPending}
                className="inline-flex items-center justify-center gap-2 rounded-lg bg-indigo-600 px-4 py-2.5 text-sm font-semibold text-white transition hover:bg-indigo-500 disabled:opacity-50"
              >
                <Plus size={16} />
                {createMutation.isPending ? 'Creating...' : 'Create link'}
              </button>
            </div>

            <p className="mt-3 text-xs text-zinc-600">
              Without an expiration date, the link remains active until revoked.
            </p>

            {createMutation.isError && (
              <p role="alert" className="mt-3 text-sm text-red-400">
                Could not create link: {createMutation.error.message}
              </p>
            )}
          </form>

          {localError && (
            <p role="alert" className="text-sm text-red-400">
              {localError}
            </p>
          )}

          <div>
            <div className="mb-3 flex items-center justify-between">
              <h3 className="text-sm font-semibold text-zinc-200">
                Existing links
              </h3>

              <span className="text-xs text-zinc-500">
                {links.length} total
              </span>
            </div>

            {linksQuery.isPending && (
              <p className="py-8 text-center text-sm text-zinc-500">
                Loading shared links...
              </p>
            )}

            {linksQuery.isError && (
              <div className="rounded-lg border border-red-900/40 bg-red-950/20 p-4">
                <p role="alert" className="text-sm text-red-400">
                  {linksQuery.error.message}
                </p>

                <button
                  type="button"
                  onClick={() => linksQuery.refetch()}
                  className="mt-3 text-xs font-medium text-indigo-400 hover:text-indigo-300"
                >
                  Try again
                </button>
              </div>
            )}

            {linksQuery.isSuccess && links.length === 0 && (
              <div className="rounded-xl border border-dashed border-zinc-800 py-10 text-center">
                <Link2 size={25} className="mx-auto text-zinc-600" />

                <p className="mt-3 text-sm text-zinc-400">
                  No shared links yet.
                </p>

                <p className="mt-1 text-xs text-zinc-600">
                  Create a link to share this file.
                </p>
              </div>
            )}

            <div className="max-h-[350px] space-y-3 overflow-y-auto">
              {links.map((link) => {
                const status = getLinkStatus(link)
                const absoluteUrl = getAbsoluteShareUrl(link)

                return (
                  <article
                    key={link.id}
                    className="rounded-xl border border-zinc-800 bg-[#09090b] p-4"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-3">
                      <span
                        className={`rounded-md px-2 py-1 text-[11px] font-semibold ${statusClass(status)}`}
                      >
                        {status}
                      </span>

                      <span className="text-[11px] text-zinc-600">
                        Created {formatDate(link.createdAt)}
                      </span>
                    </div>

                    <div className="mt-3 break-all rounded-lg bg-white/[0.03] p-3 font-mono text-xs text-zinc-400">
                      {absoluteUrl}
                    </div>

                    <div className="mt-3 flex flex-wrap items-center justify-between gap-3">
                      <p className="text-xs text-zinc-500">
                        Expires: {formatDate(link.expiresAt)}
                      </p>

                      <div className="flex items-center gap-2">
                        {status !== 'REVOKED' && (
                          <button
                            type="button"
                            onClick={() => handleCopy(link)}
                            className="inline-flex items-center gap-1.5 rounded-lg border border-zinc-800 px-3 py-2 text-xs font-medium text-zinc-300 transition hover:border-indigo-500/40 hover:text-indigo-400"
                          >
                            <Copy size={14} />
                            {copiedLinkId === link.id ? 'Copied' : 'Copy'}
                          </button>
                        )}

                        {status !== 'REVOKED' && (
                          <a
                            href={absoluteUrl}
                            target="_blank"
                            rel="noopener noreferrer"
                            aria-label="Open shared link"
                            className="rounded-lg border border-zinc-800 p-2 text-zinc-400 transition hover:text-indigo-400"
                          >
                            <ExternalLink size={15} />
                          </a>
                        )}

                        {status === 'ACTIVE' && (
                          <button
                            type="button"
                            title="Revoke link"
                            aria-label="Revoke shared link"
                            disabled={revokeMutation.isPending}
                            onClick={() => handleRevoke(link)}
                            className="rounded-lg border border-zinc-800 p-2 text-zinc-400 transition hover:border-red-500/30 hover:text-red-400 disabled:opacity-50"
                          >
                            <Trash2 size={15} />
                          </button>
                        )}
                      </div>
                    </div>
                  </article>
                )
              })}
            </div>

            {revokeMutation.isError && (
              <p role="alert" className="mt-3 text-sm text-red-400">
                Could not revoke link: {revokeMutation.error.message}
              </p>
            )}
          </div>
        </div>

        <footer className="flex justify-end border-t border-zinc-800 px-6 py-4">
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg border border-zinc-800 px-4 py-2 text-sm text-zinc-300 transition hover:bg-white/[0.04]"
          >
            Done
          </button>
        </footer>
      </section>
    </div>
  )
}