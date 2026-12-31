import { ArrowRight, Database } from 'lucide-react'
import { Link } from 'react-router'

export default function LandingPage() {
  return (
    <main className="h-screen min-h-[560px] overflow-hidden bg-[#09090b] text-zinc-100">
      <div className="pointer-events-none fixed inset-0">
        <div className="absolute left-1/2 top-[-280px] h-[560px] w-[760px] -translate-x-1/2 rounded-full bg-indigo-600/10 blur-[140px]" />
      </div>

      <div className="relative mx-auto flex h-full w-full max-w-7xl flex-col px-6">
        <header className="flex h-20 shrink-0 items-center justify-between border-b border-white/[0.07]">
          <Link to="/" className="flex items-center gap-3">
            <span className="flex h-9 w-9 items-center justify-center rounded-xl border border-indigo-400/20 bg-indigo-500/10 text-indigo-300">
              <Database size={19} />
            </span>
            <span className="text-lg font-semibold tracking-tight">
              StoreApp
            </span>
          </Link>

        </header>

        <section className="relative flex min-h-0 flex-1 flex-col items-center justify-center py-4 text-center sm:py-6">

          <h1 className="max-w-4xl text-4xl font-semibold leading-[1.08] tracking-tight sm:text-5xl lg:text-6xl">
            Everything you store,
            <span className="mt-2 block bg-gradient-to-r from-indigo-300 via-violet-300 to-indigo-400 bg-clip-text text-transparent">
              ready for more.
            </span>
          </h1>

          <p className="mt-4 max-w-2xl text-base leading-8 text-zinc-400 sm:text-lg">
            One workspace for file storage, resumable uploads, AI-powered
            search, and image generation.
          </p>

          <div className="mt-6 flex flex-col items-center gap-3 sm:flex-row">
            <Link
              to="/register"
              className="inline-flex min-w-48 items-center justify-center gap-2 rounded-xl bg-indigo-500 px-6 py-3.5 text-sm font-semibold text-white shadow-lg shadow-indigo-950/30 transition hover:bg-indigo-400"
            >
              Create your account
              <ArrowRight size={17} />
            </Link>

            <Link
              to="/login"
              className="inline-flex min-w-36 items-center justify-center rounded-xl border border-white/10 bg-white/[0.03] px-6 py-3.5 text-sm font-semibold text-zinc-200 transition hover:bg-white/[0.07]"
            >
              Log in
            </Link>
          </div>

          <p className="mt-3 text-xs text-zinc-600">
            Already have an account? Log in to your workspace.
          </p>
        </section>

        

        <footer className="flex flex-col items-center justify-between gap-3 border-t border-white/[0.07] py-3 text-xs text-zinc-600 sm:flex-row">
          <span>StoreApp</span>
          <span>File storage and AI workspace</span>
        </footer>
      </div>
    </main>
  )
}
