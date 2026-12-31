export interface ObjectResponse {
  id: string
  originalFilename: string
  contentType: string
  sizeBytes: number
  checksumSha256: string
  status: string
  createdAt: string
}

export type ObjectAvailabilityStatus =
  | 'HEALTHY'
  | 'DEGRADED'
  | 'TEMPORARILY_UNAVAILABLE'
  | 'NO_VERIFIED_COPY'
  | 'CONFIRMED_LOSS'

export interface ObjectAvailabilityResponse {
  objectId: string
  status: ObjectAvailabilityStatus
  totalChunks: number
  healthyChunks: number
  degradedChunks: number
  temporarilyUnavailableChunks: number
  noVerifiedCopyChunks: number
  confirmedLostChunks: number
}
export interface ObjectPageResponse {
  content: ObjectResponse[]
  page: number
  size: number
  totalElements: number
  totalPages: number
  first: boolean
  last: boolean
}

export interface InitializeUploadRequest {
  originalFilename: string
  contentType: string
  totalSizeBytes: number
}

export interface UploadSessionResponse {
  uploadId: string
  objectId: string
  chunkSize: number
  totalParts: number
  status: string
  uploadedPartCount: number
  uploadedPartNumbers: number[]
  expiresAt: string
}

export interface UploadPartResponse {
  uploadId: string
  partNumber: number
  sizeBytes: number
  checksumSha256: string
  createdAt: string
}

export interface UploadStatusResponse {
  uploadId: string
  objectId: string
  status: string
  totalBytes: number
  receivedBytes: number
  totalParts: number
  receivedParts: number
  distributedParts: number
  requiredReplicas: number
  chunks: ChunkProgress[]
}

export interface ChunkProgress {
  partNumber: number
  received: boolean
  sizeBytes: number
  successfulReplicas: number
  requiredReplicas: number
  distributionStatus: string
  replicas: unknown[]
}

export interface UploadProgress {
  uploadedParts: number
  totalParts: number
  percentage: number
}

export interface DownloadResult {
  blob: Blob
  filename: string
}

export type UploadProgressEventType =
  | 'UPLOAD_INITIALIZED'
  | 'PART_RECEIVED'
  | 'REPLICA_STORED'
  | 'CHUNK_DISTRIBUTED'
  | 'UPLOAD_COMPLETED'
  | 'UPLOAD_RETRY_REQUIRED'

export interface UploadProgressEvent {
  uploadId: string
  eventType: UploadProgressEventType
  partNumber: number | null
  completedParts: number | null
  totalParts: number | null
  successfulReplicas: number | null
  requiredReplicas: number | null
  message: string | null
  timestamp: string
}
