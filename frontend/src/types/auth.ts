export interface AuthUser {
  userId: string
  email: string
}

export interface LoginRequest {
  email: string
  password: string
}

export interface RegisterRequest {
  email: string
  password: string
}

export interface RegistrationResponse {
  message: string
}

export interface CsrfTokenResponse {
  token: string
  headerName: string
  parameterName: string
}
