import { useState, type FormEvent } from 'react'

import { useMutation } from '@tanstack/react-query'
import { Link, useNavigate } from 'react-router'

import { register } from '../../../lib/api/auth'

import { AuthLayout } from '../components/AuthLayout'
import { AuthField } from '../components/AuthField'

export default function RegisterPage() {
  const navigate = useNavigate()

  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')

  const registerMutation = useMutation({
    mutationFn: register,

    onSuccess: () => {
      navigate('/login', {
        replace: true,
        state: { registered: true },
      })
    },
  })

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()

    registerMutation.mutate({
      email: email.trim(),
      password,
    })
  }

  return (
    <AuthLayout
      title="Create your account"
      footer={
        <>
          Already have an account?{' '}
          <Link
            to="/login"
            className="font-medium text-indigo-300 underline-offset-4 transition-colors hover:text-indigo-200 hover:underline"
          >
            Sign in
          </Link>
        </>
      }
    >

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
          placeholder="Create a password"
          autoComplete="new-password"
          minLength={8}
          maxLength={72}
          hint="Use between 8 and 72 characters."
        />

        {registerMutation.isError && (
          <div
            role="alert"
            className="rounded-lg border border-red-900/60 bg-red-950/30 p-3 text-sm text-red-300"
          >
            {registerMutation.error.message}
          </div>
        )}

        <button
          type="submit"
          disabled={registerMutation.isPending}
          className="h-12 w-full rounded-xl bg-gradient-to-r from-indigo-500 to-violet-600 text-sm font-semibold text-white shadow-[0_10px_30px_rgba(79,70,229,0.22)] transition-all duration-200 hover:-translate-y-0.5 hover:from-indigo-400 hover:to-violet-500 hover:shadow-[0_12px_34px_rgba(79,70,229,0.30)] active:scale-[0.99] disabled:cursor-not-allowed disabled:opacity-50"
        >
          {registerMutation.isPending ? 'Creating account...' : 'Create account'}
        </button>

      </form>

    </AuthLayout>
  )
}
