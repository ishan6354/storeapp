export interface CreateSharedLinkRequest {
  expiresAt?: string | null
}

export interface SharedLinkResponse {
  id: string
  objectId: string
  shortCode: string
  createdAt: string
  expiresAt: string | null
  revokedAt: string | null
  shareUrl: string
}