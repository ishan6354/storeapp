import { Link, useNavigate } from 'react-router'

import { useMutation, useQueryClient } from '@tanstack/react-query'

import {
  FolderOpen,
  BrainCircuit,
  Search,
  Sparkles,
  LogOut,
} from 'lucide-react'

import { logout } from '../../../lib/api/auth'
import { useCurrentUser } from '../../auth/hooks/useCurrentUser'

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
    <main className="flex min-h-screen items-center justify-center bg-[#09090b] px-6 text-zinc-100">

      <section className="w-full max-w-md text-center">

        <h1 className="text-4xl font-semibold tracking-tight">
          Store<span className="text-indigo-400">App</span>
        </h1>

        <p className="mt-4 text-sm text-zinc-400">
          Signed in as {user?.email}
        </p>

        <div className="mt-9 space-y-3">

          <Link
            to="/files"
            className="flex items-center justify-center gap-2 rounded-lg bg-indigo-600 px-5 py-3 text-sm font-semibold text-white transition hover:bg-indigo-500"
          >
            <FolderOpen size={17} />
            My Files
          </Link>

          <Link
            to="/ai/search"
            className="flex items-center justify-center gap-2 rounded-lg border border-zinc-800 px-5 py-3 text-sm font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400"
          >
            <Search size={17} />
            RAG Search
          </Link>

                    <Link
            to="/ai/tools"
            className="flex items-center justify-center gap-2 rounded-lg border border-zinc-800 px-5 py-3 text-sm font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400"
          >
            <Sparkles size={17} />
            AI Workspace
          </Link>
<Link
            to="/ai/activity"
            className="flex items-center justify-center gap-2 rounded-lg border border-zinc-800 px-5 py-3 text-sm font-medium text-zinc-300 transition hover:border-indigo-500/50 hover:text-indigo-400"
          >
            <BrainCircuit size={17} />
            AI Activity
          </Link>

        </div>

        {logoutMutation.isError && (
          <p role="alert" className="mt-4 text-sm text-red-400">
            {logoutMutation.error.message}
          </p>
        )}

        <button
          type="button"
          onClick={() => logoutMutation.mutate()}
          disabled={logoutMutation.isPending}
          className="mt-7 inline-flex items-center gap-2 text-sm text-zinc-500 transition hover:text-red-400 disabled:opacity-50"
        >
          <LogOut size={15} />
          {logoutMutation.isPending ? 'Signing out...' : 'Sign out'}
        </button>

      </section>

    </main>
  )
}
