import {
  API_BASE_URL,
  apiRequest,
} from './client'

import type {
  ObjectResponse,
} from '../../features/files/types/files'

// ------------------------------------------------------------
// PREVIEW IMAGE CONTENT URL
// GET /api/ai/previews/{previewId}/content
// ------------------------------------------------------------

export function getAiImagePreviewContentUrl(
  previewId: string,
): string {
  return (
    `${API_BASE_URL}/api/ai/previews/` +
    `${encodeURIComponent(previewId)}/content`
  )
}

// ------------------------------------------------------------
// SAVE PREVIEW AS PERMANENT OBJECT
// POST /api/ai/previews/{previewId}/save
// ------------------------------------------------------------

export async function saveAiImagePreview(
  previewId: string,
): Promise<ObjectResponse> {
  return apiRequest<ObjectResponse>(
    `/api/ai/previews/${encodeURIComponent(previewId)}/save`,
    {
      method: 'POST',
    },
  )
}

// ------------------------------------------------------------
// DISCARD TEMPORARY PREVIEW
// DELETE /api/ai/previews/{previewId}
// ------------------------------------------------------------

export async function discardAiImagePreview(
  previewId: string,
): Promise<void> {
  return apiRequest<void>(
    `/api/ai/previews/${encodeURIComponent(previewId)}`,
    {
      method: 'DELETE',
    },
  )
}