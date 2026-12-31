export type AiJobType =
  | 'DOCUMENT_INDEXING'
  | 'RAG_QUESTION'
  | 'IMAGE_GENERATION'

export type AiJobStatus =
  | 'QUEUED'
  | 'RUNNING'
  | 'CANCELLING'
  | 'COMPLETED'
  | 'FAILED'
  | 'CANCELLED'

export interface AiJobResponse {
  id: string
  jobType: AiJobType
  status: AiJobStatus

  inputObjectId: string | null
  outputObjectId: string | null

  progressPercent: number
  statusMessage: string | null
  resultPayload: string | null

  errorCode: string | null
  errorMessage: string | null

  attemptCount: number
  maxAttempts: number

  createdAt: string
  updatedAt: string
  startedAt: string | null
  completedAt: string | null
  cancelledAt: string | null
}

export interface AiJobPage {
  content: AiJobResponse[]
  number: number
  size: number
  totalElements: number
  totalPages: number
  first: boolean
  last: boolean
  empty: boolean
}

export interface CreateAiJobRequest {
  jobType: AiJobType
  inputObjectId?: string | null
  parameters?: Record<string, unknown> | null
}

// ------------------------------------------------------------
// RAG DOCUMENT RETRIEVAL
// ------------------------------------------------------------

export type DocumentSourceType = 'DOCUMENT' | 'IMAGE'

export interface RagRetrievalRequest {
  query: string
  objectIds?: string[] | null
  topK?: number | null
  sourceType?: DocumentSourceType | null
}

export interface RagRetrievedChunk {
  id: string
  score: number
  ownerId: string
  objectId: string
  indexVersionId: string
  attemptNumber: number
  documentChecksum: string
  sourceType: string
  filename: string
  chunkIndex: number | null
  text: string
  sourceLocations: unknown[]
}

export interface RagRetrievalResponse {
  results: RagRetrievedChunk[]
  cacheHit: boolean
}

// ------------------------------------------------------------
// RAG IMAGE SEARCH
// ------------------------------------------------------------

export interface ImageSearchRequest {
  query: string
  topK?: number | null
}

export interface ImageSearchResult {
  objectId: string
  originalFilename: string
  contentType: string
  sizeBytes: number
  similarityScore: number
  downloadUrl: string
}

export interface ImageSearchResponse {
  results: ImageSearchResult[]
}
// ------------------------------------------------------------
// STABLE DIFFUSION IMAGE PREVIEW
// ------------------------------------------------------------

export interface AiImagePreviewResultPayload {
  previewId: string
  contentType: 'image/png'
  width: number
  height: number
  sizeBytes: number
  checksumSha256: string
  generationSeed: number | null
  generationDurationMs: number
  expiresAt: string
  previewUrl: string
}