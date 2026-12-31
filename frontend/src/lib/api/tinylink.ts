import { apiRequest } from './client'

import type {
  CreateSharedLinkRequest,
  SharedLinkResponse,
} from '../../features/tinylink/types/tinylink'

// ------------------------------------------------------------
// QUERY KEY
// ------------------------------------------------------------

export const sharedLinksQueryKey = ['shared-links'] as const

// ------------------------------------------------------------
// CREATE SHARING LINK
// POST /api/objects/{objectId}/share-links
// ------------------------------------------------------------

export async function createSharedLink(
  objectId: string,
  request: CreateSharedLinkRequest = {},
): Promise<SharedLinkResponse> {
  return apiRequest<SharedLinkResponse>(
    `/api/objects/${encodeURIComponent(objectId)}/share-links`,
    {
      method: 'POST',
      body: JSON.stringify(request),
    },
  )
}

// ------------------------------------------------------------
// LIST SHARING LINKS
// GET /api/objects/{objectId}/share-links
// ------------------------------------------------------------

export async function listSharedLinks(
  objectId: string,
): Promise<SharedLinkResponse[]> {
  return apiRequest<SharedLinkResponse[]>(
    `/api/objects/${encodeURIComponent(objectId)}/share-links`,
  )
}

// ------------------------------------------------------------
// REVOKE SHARING LINK
// DELETE /api/objects/{objectId}/share-links/{linkId}
// ------------------------------------------------------------

export async function revokeSharedLink(
  objectId: string,
  linkId: string,
): Promise<void> {
  return apiRequest<void>(
    `/api/objects/${encodeURIComponent(objectId)}/share-links/${encodeURIComponent(linkId)}`,
    {
      method: 'DELETE',
    },
  )
}