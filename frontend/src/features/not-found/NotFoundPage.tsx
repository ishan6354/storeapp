import { Link } from 'react-router'

export default function NotFoundPage() {
  return (
    <main className="flex min-h-screen flex-col items-center justify-center bg-[#09090b] px-6 text-zinc-100">
      <p className="text-sm font-medium tracking-widest text-indigo-400">
        404
      </p>

      <h1 className="mt-3 text-2xl font-semibold">
        Page not found
      </h1>

      <Link
        to="/"
        className="mt-5 text-sm text-zinc-400 transition hover:text-indigo-400"
      >
        Back to StoreApp
      </Link>
    </main>
  )
}
