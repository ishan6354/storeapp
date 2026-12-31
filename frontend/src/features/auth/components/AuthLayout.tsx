import type { ReactNode } from 'react'

interface AuthLayoutProps {
  title: string
  children: ReactNode
  footer: ReactNode
}

export function AuthLayout({
  title,
  children,
  footer,
}: AuthLayoutProps) {
  return (
    <main className="relative isolate flex min-h-screen min-h-[100svh] items-center justify-center overflow-x-hidden bg-[#09090b] px-5 py-10 text-zinc-100">

      {/* Subtle background lighting */}
      <div className="pointer-events-none absolute inset-0 -z-10 overflow-hidden">
        <div className="absolute -top-64 left-1/2 h-[500px] w-[500px] -translate-x-1/2 rounded-full bg-indigo-600/[0.12] blur-[120px]" />

        <div className="absolute -bottom-72 -right-40 h-[450px] w-[450px] rounded-full bg-violet-600/[0.08] blur-[120px]" />
      </div>

      <section className="w-full max-w-[420px]">
        <div className="relative">

          <div className="mb-9">

            <h1 className="text-center text-3xl font-semibold tracking-tight text-white sm:text-[2rem]">
              {title}
            </h1>
          </div>

          {children}

        </div>

        {/* Footer */}
        <div className="mt-8 text-center text-sm text-zinc-500">
          {footer}
        </div>

        <p className="mt-8 text-center text-[11px] text-zinc-600">
          StoreApp · Secure session-based authentication
        </p>

      </section>
    </main>
  )
}
