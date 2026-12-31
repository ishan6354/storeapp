import type { PropsWithChildren } from 'react'

import { Navigate } from 'react-router'

import { useCurrentUser } from '../hooks/useCurrentUser'

export default function ProtectedRoute({
  children,
}: PropsWithChildren) {
  const {
    data: user,
    isPending,
    isError,
    error,
    refetch,
  } = useCurrentUser()

  if (isPending) {
    return (
      <main className="flex min-h-screen items-center justify-center bg-[#09090b] text-sm text-zinc-400">
        Loading StoreApp...
      </main>
    )
  }

  if (isError) {
    return (
      <main className="flex min-h-screen flex-col items-center justify-center gap-4 bg-[#09090b] px-6 text-center text-zinc-100">
        <h1 className="text-lg font-semibold">
          Unable to connect to StoreApp
        </h1>

        <p className="max-w-md text-sm text-zinc-400">
          {error.message}
        </p>

        <button
          onClick={() => refetch()}
          className="rounded-lg bg-indigo-600 px-5 py-2.5 text-sm font-medium hover:bg-indigo-500"
        >
          Try again
        </button>
      </main>
    )
  }

  if (!user) {
    return <Navigate to="/login" replace />
  }

  return <>{children}</>
}
