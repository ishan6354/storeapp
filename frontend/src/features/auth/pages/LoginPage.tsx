import { useState, type FormEvent } from 'react'

import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Link, useLocation, useNavigate } from 'react-router'

import { login, authQueryKey } from '../../../lib/api/auth'

import { AuthLayout } from '../components/AuthLayout'
import { AuthField } from '../components/AuthField'

export default function LoginPage() {
  const navigate = useNavigate()
  const location = useLocation()
  const queryClient = useQueryClient()

  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')

  const registrationCompleted =
    (location.state as { registered?: boolean } | null)?.registered === true

  const loginMutation = useMutation({
    mutationFn: login,

    onSuccess: (user) => {
      queryClient.setQueryData(authQueryKey, user)
      navigate('/dashboard', { replace: true })
    },
  })

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()

    loginMutation.mutate({
      email: email.trim(),
      password,
    })
  }

  return (
    <AuthLayout
      title="Sign in to StoreApp"
      footer={
        <>
          Don't have an account?{' '}
          <Link
            to="/register"
            className="font-medium text-indigo-300 underline-offset-4 transition-colors hover:text-indigo-200 hover:underline"
          >
            Create account
          </Link>
        </>
      }
    >

      {registrationCompleted && (
        <div className="mb-5 rounded-lg border border-emerald-900/70 bg-emerald-950/30 p-3 text-sm text-emerald-300">
          Registration request processed. You can now try signing in.
        </div>
      )}

      <form onSubmit={handleSubmit} className="space-y-6">

        <AuthField
          id="email"
          label="Email address"
          type="email"
          value={email}
          onChange={setEmail}
          placeholder="you@example.com"
          autoComplete="email"
          maxLength={320}
        />

        <AuthField
          id="password"
          label="Password"
          type="password"
          value={password}
          onChange={setPassword}
          placeholder="Enter your password"
          autoComplete="current-password"
          maxLength={72}
        />

        {loginMutation.isError && (
          <div
            role="alert"
            className="rounded-lg border border-red-900/60 bg-red-950/30 p-3 text-sm text-red-300"
          >
            {loginMutation.error.message}
          </div>
        )}

        <button
          type="submit"
          disabled={loginMutation.isPending}
          className="h-12 w-full rounded-xl bg-gradient-to-r from-indigo-500 to-violet-600 text-sm font-semibold text-white shadow-[0_10px_30px_rgba(79,70,229,0.22)] transition-all duration-200 hover:-translate-y-0.5 hover:from-indigo-400 hover:to-violet-500 hover:shadow-[0_12px_34px_rgba(79,70,229,0.30)] active:scale-[0.99] disabled:cursor-not-allowed disabled:opacity-50"
        >
          {loginMutation.isPending ? 'Signing in...' : 'Sign in'}
        </button>

      </form>

    </AuthLayout>
  )
}
