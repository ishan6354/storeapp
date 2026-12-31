import { apiRequest, ApiError } from './client'

import type {
  AuthUser,
  LoginRequest,
  RegisterRequest,
  RegistrationResponse,
} from '../../types/auth'

// React Query uses this key to identify the current session.
export const authQueryKey = ['auth', 'current-user'] as const

// Returns the authenticated user's information.
// HTTP 401 means the visitor is simply not logged in.
export async function getCurrentUser(): Promise<AuthUser | null> {
  try {
    return await apiRequest<AuthUser>('/api/auth/me')
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      return null
    }

    throw error
  }
}

// Authenticates the user and creates a backend session.
export async function login(
  credentials: LoginRequest,
): Promise<AuthUser> {
  return apiRequest<AuthUser>('/api/auth/login', {
    method: 'POST',
    body: JSON.stringify(credentials),
  })
}

// Registers an account.
// Registration does not automatically authenticate the user.
export async function register(
  details: RegisterRequest,
): Promise<RegistrationResponse> {
  return apiRequest<RegistrationResponse>('/api/auth/register', {
    method: 'POST',
    body: JSON.stringify(details),
  })
}

// Invalidates the server-side session.
export async function logout(): Promise<void> {
  await apiRequest<void>('/api/auth/logout', {
    method: 'POST',
  })
}
