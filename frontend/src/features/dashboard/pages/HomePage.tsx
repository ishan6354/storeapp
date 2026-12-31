import { Link, useNavigate } from 'react-router'
import { useMutation, useQueryClient } from '@tanstack/react-query'

import {
  Activity,
  ArrowRight,
  BrainCircuit,
  FolderOpen,
  LogOut,
  Search,
  Sparkles,
} from 'lucide-react'

import { logout } from '../../../lib/api/auth'
import { useCurrentUser } from '../../auth/hooks/useCurrentUser'

const destinations = [
  {
    title: 'My Files',
    description: 'Manage your files, uploads and sharing.',
    label: 'FILE STORAGE',
    to: '/files',
    icon: FolderOpen,
    action: 'Explore files',
  },
  {
    title: 'AI Workspace',
    description: 'Generate images and ask questions about your content.',
    label: 'GENERATIVE AI',
    to: '/ai/tools',
    icon: Sparkles,
    action: 'Open workspace',
  },
  {
    title: 'RAG Search',
    description: 'Discover relevant information across indexed content.',
    label: 'INTELLIGENT SEARCH',
    to: '/ai/search',
    icon: Search,
    action: 'Search content',
  },
  {
    title: 'AI Activity',
    description: 'Monitor jobs, progress and generated previews.',
    label: 'JOB MONITORING',
    to: '/ai/activity',
    icon: BrainCircuit,
    action: 'View activity',
  },
]

export default function HomePage() {
  const navigate = useNavigate()
  const queryClient = useQueryClient()

  const { data: user } = useCurrentUser()

  const logoutMutation = useMutation({
    mutationFn: logout,

    onSuccess: () => {
      queryClient.clear()
      navigate('/login', { replace: true })
    },
  })

  return (
    <main className="relative min-h-[100svh] overflow-x-hidden bg-[#09090b] text-zinc-100 lg:h-[100svh] lg:min-h-0 lg:overflow-hidden">

      {/* Ambient background lighting */}
      <div
        aria-hidden="true"
        className="pointer-events-none fixed inset-0 overflow-hidden"
      >
        <div className="absolute -top-64 left-1/3 h-[520px] w-[520px] rounded-full bg-indigo-600/[0.09] blur-[150px]" />
        <div className="absolute -bottom-72 right-0 h-[500px] w-[500px] rounded-full bg-violet-600/[0.07] blur-[150px]" />
      </div>

      <div className="relative mx-auto flex min-h-[100svh] w-full max-w-7xl flex-col px-5 py-4 sm:px-8 lg:h-full lg:min-h-0 lg:py-5">

        {/* Header */}
        <header className="flex shrink-0 items-center justify-between gap-3 border-b border-white/[0.07] pb-4">

          <Link
            to="/dashboard"
            className="group flex items-center gap-3"
          >
            <span className="flex h-9 w-9 items-center justify-center rounded-xl border border-indigo-400/20 bg-indigo-500/10 text-indigo-300 transition-colors duration-200 group-hover:bg-indigo-500/20">
              <FolderOpen size={18} />
            </span>

            <span className="text-lg font-semibold tracking-tight">
              StoreApp
            </span>
          </Link>

          <div className="flex items-center gap-3">

            <span className="hidden max-w-[220px] truncate text-sm text-zinc-400 sm:block">
              {user?.email}
            </span>

            <button
              type="button"
              onClick={() => logoutMutation.mutate()}
              disabled={logoutMutation.isPending}
              className="inline-flex items-center gap-2 rounded-xl border border-white/10 bg-white/[0.035] px-3.5 py-2 text-xs text-zinc-300 transition-all duration-200 hover:border-red-400/25 hover:bg-red-500/[0.07] hover:text-red-300 disabled:cursor-not-allowed disabled:opacity-50"
            >
              <LogOut size={14} />
              {logoutMutation.isPending ? 'Signing out...' : 'Sign out'}
            </button>

          </div>
        </header>

        {/* Workspace introduction */}
        <section className="shrink-0 pb-5 pt-7">

          <h1 className="text-3xl font-semibold tracking-tight text-white sm:text-4xl">
            Your workspace<span className="text-indigo-400">.</span>
          </h1>

          <p className="mt-2 max-w-xl text-sm leading-6 text-zinc-400">
            Everything you need to manage your files and explore
            the possibilities of AI, all in one place.
          </p>

        </section>

        {/* Navigation cards */}
        <section
          aria-label="Workspace destinations"
          className="grid gap-3 sm:grid-cols-2 lg:min-h-0 lg:flex-1 lg:grid-rows-2"
        >

          {destinations.map((destination) => {
            const Icon = destination.icon

            return (
              <Link
                key={destination.to}
                to={destination.to}
                className="group relative flex min-h-[180px] flex-col overflow-hidden rounded-2xl border border-white/[0.08] bg-white/[0.025] p-5 transition-all duration-300 hover:-translate-y-0.5 hover:border-indigo-400/25 hover:bg-indigo-500/[0.045] hover:shadow-[0_18px_50px_rgba(79,70,229,0.09)] lg:min-h-0"
              >

                <div className="flex items-center justify-between">

                  <span className="flex h-9 w-9 items-center justify-center rounded-xl border border-indigo-400/15 bg-indigo-500/[0.08] text-indigo-300 transition-colors duration-300 group-hover:border-indigo-400/30 group-hover:bg-indigo-500/[0.14]">
                    <Icon size={18} />
                  </span>

                  <ArrowRight
                    size={17}
                    className="text-zinc-600 transition-all duration-300 group-hover:translate-x-1 group-hover:text-indigo-300"
                  />

                </div>

                <div className="mt-4">

                  <p className="text-[10px] font-medium tracking-[0.16em] text-zinc-500">
                    {destination.label}
                  </p>

                  <h2 className="mt-1.5 text-lg font-semibold tracking-tight text-zinc-100">
                    {destination.title}
                  </h2>

                  <p className="mt-1.5 max-w-sm text-xs leading-5 text-zinc-500 sm:text-sm">
                    {destination.description}
                  </p>

                </div>

                <p className="mt-auto pt-4 text-sm font-medium text-indigo-300 transition-colors group-hover:text-indigo-200">
                  {destination.action}
                </p>

              </Link>
            )
          })}

        </section>

        {/* Logout error */}
        {logoutMutation.isError && (
          <p
            role="alert"
            className="mt-3 shrink-0 rounded-xl border border-red-900/50 bg-red-950/20 px-4 py-2.5 text-sm text-red-300"
          >
            {logoutMutation.error.message}
          </p>
        )}

        {/* Footer */}
        <footer className="mt-auto flex shrink-0 flex-wrap items-center justify-between gap-3 border-t border-white/[0.07] pt-4 text-xs text-zinc-600">
          <span>StoreApp</span>

          <span className="inline-flex items-center gap-2">
            <Activity size={13} />
            Your files. Your workspace.
          </span>
        </footer>

      </div>
    </main>
  )
}