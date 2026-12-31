import type { CsrfTokenResponse } from '../../types/auth'

export const API_BASE_URL = (
  import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080'
).replace(/\/+$/, '')

export class ApiError extends Error {
  readonly status: number

  constructor(message: string, status: number) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

export async function fetchCsrfToken(): Promise<CsrfTokenResponse> {
  const response = await fetch(`${API_BASE_URL}/api/auth/csrf`, {
    method: 'GET',
    credentials: 'include',
    headers: {
      Accept: 'application/json',
    },
  })

  if (!response.ok) {
    throw new ApiError(
      'Unable to obtain the security token.',
      response.status,
    )
  }

  const token = await response.json() as CsrfTokenResponse

  if (!token.token || !token.headerName) {
    throw new Error('The backend returned an invalid CSRF token.')
  }

  return token
}

async function extractErrorMessage(
  response: Response,
): Promise<string> {
  const responseText = await response.text()

  if (responseText) {
    try {
      const body = JSON.parse(responseText) as Record<string, unknown>

      for (const field of ['detail', 'message', 'error', 'title']) {
        if (typeof body[field] === 'string') {
          return body[field]
        }
      }
    } catch {
      return responseText
    }
  }

  return `Request failed with status ${response.status}.`
}

export async function apiRequest<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  const method = (options.method || 'GET').toUpperCase()
  const headers = new Headers(options.headers)

  headers.set('Accept', 'application/json')

  const safeMethod = ['GET', 'HEAD', 'OPTIONS'].includes(method)

  if (!safeMethod) {
    const csrf = await fetchCsrfToken()
    headers.set(csrf.headerName, csrf.token)
  }

  if (
    options.body &&
    !(options.body instanceof FormData) &&
    !headers.has('Content-Type')
  ) {
    headers.set('Content-Type', 'application/json')
  }

  const response = await fetch(`${API_BASE_URL}${path}`, {
    ...options,
    method,
    headers,
    credentials: 'include',
  })

  if (!response.ok) {
    throw new ApiError(
      await extractErrorMessage(response),
      response.status,
    )
  }

  if (response.status === 204 || response.status === 202) {
    return undefined as T
  }

  const responseText = await response.text()

  if (!responseText) {
    return undefined as T
  }

  return JSON.parse(responseText) as T
}

// Downloads binary content rather than attempting to parse it as JSON.
export async function apiDownload(path: string) {
  const response = await fetch(`${API_BASE_URL}${path}`, {
    method: 'GET',
    credentials: 'include',
  })

  if (!response.ok) {
    throw new ApiError(
      await extractErrorMessage(response),
      response.status,
    )
  }

  const disposition = response.headers.get('Content-Disposition') || ''

  const encodedFilename = disposition.match(
    /filename\*=UTF-8''([^;]+)/i,
  )

  const regularFilename = disposition.match(
    /filename="?([^";]+)"?/i,
  )

  let filename = 'download'

  if (encodedFilename) {
    try {
      filename = decodeURIComponent(encodedFilename[1])
    } catch {
      filename = 'download'
    }
  } else if (regularFilename) {
    filename = regularFilename[1]
  }

  return {
    blob: await response.blob(),
    filename,
  }
}


