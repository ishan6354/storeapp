import type { ReactNode } from 'react'
import { Link } from 'react-router'

interface AuthLayoutProps {
  eyebrow: string
  title: string
  description: string
  children: ReactNode
  footer: ReactNode
}

export function AuthLayout({
  eyebrow,
  title,
  description,
  children,
  footer,
}: AuthLayoutProps) {
  return (
    <main className="relative isolate flex min-h-screen items-center justify-center overflow-hidden bg-[#09090b] px-5 py-12 text-zinc-100">

      {/* Subtle background lighting */}
      <div className="pointer-events-none absolute inset-0 -z-10 overflow-hidden">
        <div className="absolute -top-64 left-1/2 h-[500px] w-[500px] -translate-x-1/2 rounded-full bg-indigo-600/[0.12] blur-[120px]" />

        <div className="absolute -bottom-72 -right-40 h-[450px] w-[450px] rounded-full bg-violet-600/[0.08] blur-[120px]" />
      </div>

      <section className="w-full max-w-[410px]">

        {/* Brand */}
        <Link to="/" className="mb-8 flex items-center justify-center gap-3">
          <span className="flex h-10 w-10 items-center justify-center rounded-xl bg-gradient-to-br from-indigo-500 to-violet-600 text-lg font-bold text-white shadow-lg shadow-indigo-950/40">
            S
          </span>

          <span className="text-2xl font-bold tracking-tight">
            Store<span className="text-indigo-400">App</span>
          </span>
        </Link>

        {/* Authentication card */}
        <div className="rounded-2xl border border-white/[0.09] bg-[#111116]/95 p-7 shadow-2xl shadow-black/30 backdrop-blur-xl sm:p-9">

          <div className="mb-7">
            <p className="text-[11px] font-semibold uppercase tracking-[0.18em] text-indigo-400">
              {eyebrow}
            </p>

            <h1 className="mt-3 text-2xl font-semibold tracking-tight text-white">
              {title}
            </h1>

            <p className="mt-2 text-sm leading-6 text-zinc-400">
              {description}
            </p>
          </div>

          {children}

        </div>

        {/* Footer */}
        <div className="mt-6 text-center text-sm text-zinc-500">
          {footer}
        </div>

        <p className="mt-8 text-center text-[11px] text-zinc-600">
          StoreApp · Secure session-based authentication
        </p>

      </section>
    </main>
  )
}
