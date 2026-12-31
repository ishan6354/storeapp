import { apiDownload, apiRequest } from './client'

import type {
  ObjectPageResponse,
  ObjectResponse,
  ObjectAvailabilityResponse,
  UploadSessionResponse,
  UploadPartResponse,
  UploadStatusResponse,
  UploadProgress,
} from '../../features/files/types/files'

// ------------------------------------------------------------
// OBJECT LISTING
// ------------------------------------------------------------

export async function listObjects(
  page = 0,
  size = 20,
): Promise<ObjectPageResponse> {
  return apiRequest<ObjectPageResponse>(
    `/api/objects?page=${page}&size=${size}`,
  )
}

// ------------------------------------------------------------
// OBJECT METADATA
// ------------------------------------------------------------

export async function getObjectMetadata(
  objectId: string,
): Promise<ObjectResponse> {
  return apiRequest<ObjectResponse>(
    `/api/objects/${encodeURIComponent(objectId)}/metadata`,
  )
}

// ------------------------------------------------------------
// OBJECT DOWNLOAD
// ------------------------------------------------------------

export async function downloadObject(objectId: string) {
  return apiDownload(
    `/api/objects/${encodeURIComponent(objectId)}`,
  )
}

// ------------------------------------------------------------
// OBJECT DELETION
// ------------------------------------------------------------

export async function deleteObject(
  objectId: string,
): Promise<void> {
  return apiRequest<void>(
    `/api/objects/${encodeURIComponent(objectId)}`,
    {
      method: 'DELETE',
    },
  )
}

// ------------------------------------------------------------
// INITIALIZE MULTIPART UPLOAD
// ------------------------------------------------------------

export async function initializeUpload(
  file: File,
): Promise<UploadSessionResponse> {
  return apiRequest<UploadSessionResponse>('/api/uploads', {
    method: 'POST',
    body: JSON.stringify({
      originalFilename: file.name,
      contentType: file.type || 'application/octet-stream',
      totalSizeBytes: file.size,
    }),
  })
}

// ------------------------------------------------------------
// UPLOAD ONE PART
// ------------------------------------------------------------

export async function uploadPart(
  uploadId: string,
  partNumber: number,
  chunk: Blob,
  filename: string,
): Promise<UploadPartResponse> {
  const formData = new FormData()

  formData.append('file', chunk, filename)

  return apiRequest<UploadPartResponse>(
    `/api/uploads/${encodeURIComponent(uploadId)}/parts/${partNumber}`,
    {
      method: 'PUT',
      body: formData,
    },
  )
}

// ------------------------------------------------------------
// COMPLETE MULTIPART UPLOAD
// ------------------------------------------------------------

export async function completeUpload(
  uploadId: string,
): Promise<ObjectResponse> {
  return apiRequest<ObjectResponse>(
    `/api/uploads/${encodeURIComponent(uploadId)}/complete`,
    {
      method: 'POST',
    },
  )
}

// ------------------------------------------------------------
// RETRIEVE UPLOAD SESSION
// ------------------------------------------------------------

export async function getUploadSession(
  uploadId: string,
): Promise<UploadSessionResponse> {
  return apiRequest<UploadSessionResponse>(
    `/api/uploads/${encodeURIComponent(uploadId)}`,
  )
}

// ------------------------------------------------------------
// RETRIEVE DETAILED UPLOAD STATUS
// ------------------------------------------------------------

export async function getUploadStatus(
  uploadId: string,
): Promise<UploadStatusResponse> {
  return apiRequest<UploadStatusResponse>(
    `/api/uploads/${encodeURIComponent(uploadId)}/status`,
  )
}

// ------------------------------------------------------------
// ABORT AN UPLOAD
// ------------------------------------------------------------

export async function abortUpload(
  uploadId: string,
): Promise<void> {
  return apiRequest<void>(
    `/api/uploads/${encodeURIComponent(uploadId)}`,
    {
      method: 'DELETE',
    },
  )
}

// ------------------------------------------------------------
// COMPLETE FILE UPLOAD WORKFLOW
// ------------------------------------------------------------

export async function uploadFileInParts(
  file: File,
  onProgress?: (progress: UploadProgress) => void,
  onSessionInitialized?: (
    session: UploadSessionResponse
  ) => Promise<void> | void,
): Promise<ObjectResponse> {

  if (file.size <= 0) {
    throw new Error('Empty files cannot be uploaded.')
  }

  const session = await initializeUpload(file)

  if (
    session.chunkSize <= 0 ||
    session.totalParts <= 0
  ) {
    throw new Error('Invalid upload configuration.')
  }

  // Establish the STOMP subscription before uploading parts.
  await onSessionInitialized?.(session)

  const uploadedParts = new Set(
    session.uploadedPartNumbers || [],
  )

  let completedParts = uploadedParts.size

  for (
    let partNumber = 1;
    partNumber <= session.totalParts;
    partNumber++
  ) {

    if (!uploadedParts.has(partNumber)) {

      const start =
        (partNumber - 1) * session.chunkSize

      const end = Math.min(
        start + session.chunkSize,
        file.size,
      )

      const chunk = file.slice(start, end)

      if (chunk.size <= 0) {
        throw new Error(`Invalid file part: ${partNumber}`)
      }

      await uploadPart(
        session.uploadId,
        partNumber,
        chunk,
        file.name,
      )

      completedParts++
    }

    onProgress?.({
      uploadedParts: completedParts,
      totalParts: session.totalParts,
      percentage: Math.round(
        completedParts / session.totalParts * 100,
      ),
    })
  }

  return completeUpload(session.uploadId)
}
// ------------------------------------------------------------
// ------------------------------------------------------------
// SINGLE-REQUEST OBJECT UPLOAD
// ------------------------------------------------------------

export async function uploadObject(
  file: File,
): Promise<ObjectResponse> {
  if (file.size <= 0) {
    throw new Error('Empty files cannot be uploaded.')
  }

  const formData = new FormData()

  formData.append('file', file, file.name)

  return apiRequest<ObjectResponse>('/api/objects', {
    method: 'POST',
    body: formData,
  })
}

// ------------------------------------------------------------
// OBJECT AVAILABILITY
// ------------------------------------------------------------

export const objectAvailabilityQueryKey = [
  'object-availability',
] as const

export async function getObjectAvailability(
  objectId: string,
): Promise<ObjectAvailabilityResponse> {
  return apiRequest<ObjectAvailabilityResponse>(
    `/api/objects/${encodeURIComponent(objectId)}/availability`,
  )
}
// QUERY KEYS
// ------------------------------------------------------------

export const objectQueryKey = ['objects'] as const


