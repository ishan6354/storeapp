import {
  ArrowRight,
  BrainCircuit,
  Database,
  Search,
  UploadCloud,
} from 'lucide-react'
import { Link } from 'react-router'

const features = [
  {
    icon: Database,
    title: 'Reliable file storage',
    description:
      'Store and manage your files through StoreApp’s distributed storage system.',
  },
  {
    icon: UploadCloud,
    title: 'Resumable uploads',
    description:
      'Upload large files in parts and continue interrupted uploads.',
  },
  {
    icon: BrainCircuit,
    title: 'AI-powered tools',
    description:
      'Generate images and use AI-powered search to discover relevant content.',
  },
  {
    icon: Search,
    title: 'Search your content',
    description:
      'Retrieve relevant document and image content using natural-language queries.',
  },
]

export default function LandingPage() {
  return (
    <main className="min-h-screen overflow-hidden bg-[#09090b] text-zinc-100">
      <div className="pointer-events-none fixed inset-0">
        <div className="absolute left-1/2 top-[-280px] h-[560px] w-[760px] -translate-x-1/2 rounded-full bg-indigo-600/10 blur-[140px]" />
      </div>

      <div className="relative mx-auto max-w-7xl px-6">
        <header className="flex h-20 items-center justify-between border-b border-white/[0.07]">
          <Link to="/" className="flex items-center gap-3">
            <span className="flex h-9 w-9 items-center justify-center rounded-xl border border-indigo-400/20 bg-indigo-500/10 text-indigo-300">
              <Database size={19} />
            </span>
            <span className="text-lg font-semibold tracking-tight">
              StoreApp
            </span>
          </Link>

        </header>

        <section className="relative flex min-h-[570px] flex-col items-center justify-center py-24 text-center">
          <div className="mb-7 inline-flex items-center gap-2 rounded-full border border-indigo-400/20 bg-indigo-500/[0.08] px-4 py-2 text-xs font-medium tracking-wide text-indigo-300">
            <span className="h-1.5 w-1.5 rounded-full bg-indigo-400" />
            YOUR FILES. YOUR WORKSPACE.
          </div>

          <h1 className="max-w-4xl text-5xl font-semibold leading-[1.08] tracking-tight sm:text-6xl lg:text-7xl">
            Everything you store,
            <span className="mt-2 block bg-gradient-to-r from-indigo-300 via-violet-300 to-indigo-400 bg-clip-text text-transparent">
              ready for more.
            </span>
          </h1>

          <p className="mt-7 max-w-2xl text-base leading-8 text-zinc-400 sm:text-lg">
            One workspace for file storage, resumable uploads, AI-powered
            search, and image generation.
          </p>

          <div className="mt-10 flex flex-col items-center gap-3 sm:flex-row">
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

          <p className="mt-5 text-xs text-zinc-600">
            Already have an account? Log in to your workspace.
          </p>
        </section>

        <section className="border-t border-white/[0.07] py-16">
          <div className="mb-10 text-center">
            <p className="text-xs font-semibold uppercase tracking-[0.2em] text-indigo-300">
              THE WORKSPACE
            </p>
            <h2 className="mt-3 text-2xl font-semibold tracking-tight sm:text-3xl">
              More than file storage
            </h2>
            <p className="mt-3 text-sm text-zinc-500">
              The tools available in your StoreApp workspace.
            </p>
          </div>

          <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
            {features.map((feature) => {
              const Icon = feature.icon

              return (
                <article
                  key={feature.title}
                  className="rounded-2xl border border-white/[0.07] bg-[#111116]/80 p-6 transition hover:border-indigo-400/20 hover:bg-[#15151d]"
                >
                  <div className="mb-5 flex h-10 w-10 items-center justify-center rounded-xl border border-indigo-400/15 bg-indigo-500/[0.08] text-indigo-300">
                    <Icon size={19} />
                  </div>

                  <h3 className="text-sm font-semibold text-zinc-100">
                    {feature.title}
                  </h3>

                  <p className="mt-2 text-sm leading-6 text-zinc-500">
                    {feature.description}
                  </p>
                </article>
              )
            })}
          </div>
        </section>

        <footer className="flex flex-col items-center justify-between gap-3 border-t border-white/[0.07] py-7 text-xs text-zinc-600 sm:flex-row">
          <span>StoreApp</span>
          <span>File storage and AI workspace</span>
        </footer>
      </div>
    </main>
  )
}
