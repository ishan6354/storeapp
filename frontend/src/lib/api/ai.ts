import { apiRequest } from './client'

import type {
  AiJobPage,
  AiJobResponse,
  CreateAiJobRequest,
} from '../../features/ai/types/ai'

import type {
  RagRetrievalRequest,
  RagRetrievalResponse,
  ImageSearchRequest,
  ImageSearchResponse,
} from '../../features/ai/types/ai'

export const aiJobsQueryKey = ['ai-jobs'] as const

// ------------------------------------------------------------
// CREATE PUBLIC AI JOB
// ------------------------------------------------------------

export async function createAiJob(
  request: CreateAiJobRequest,
): Promise<AiJobResponse> {
  return apiRequest<AiJobResponse>('/api/ai/jobs', {
    method: 'POST',
    body: JSON.stringify(request),
  })
}

// ------------------------------------------------------------
// LIST PUBLIC AI JOBS
// ------------------------------------------------------------

export async function listAiJobs(
  page = 0,
  size = 20,
): Promise<AiJobPage> {
  return apiRequest<AiJobPage>(
    `/api/ai/jobs?page=${page}&size=${size}`,
  )
}

// ------------------------------------------------------------
// GET INDIVIDUAL AI JOB
// ------------------------------------------------------------

export async function getAiJob(
  jobId: string,
): Promise<AiJobResponse> {
  return apiRequest<AiJobResponse>(
    `/api/ai/jobs/${encodeURIComponent(jobId)}`,
  )
}

// ------------------------------------------------------------
// CANCEL AI JOB
// ------------------------------------------------------------

export async function cancelAiJob(
  jobId: string,
): Promise<AiJobResponse> {
  return apiRequest<AiJobResponse>(
    `/api/ai/jobs/${encodeURIComponent(jobId)}`,
    {
      method: 'DELETE',
    },
  )
}

// ------------------------------------------------------------
// RAG DOCUMENT RETRIEVAL
// ------------------------------------------------------------

export const ragRetrievalQueryKey = ['rag-retrieval'] as const

export async function retrieveRag(
  request: RagRetrievalRequest,
): Promise<RagRetrievalResponse> {
  return apiRequest<RagRetrievalResponse>('/api/ai/rag/retrieve', {
    method: 'POST',
    body: JSON.stringify(request),
  })
}

// ------------------------------------------------------------
// RAG IMAGE SEARCH
// ------------------------------------------------------------

export const imageSearchQueryKey = ['image-search'] as const

export async function searchImages(
  request: ImageSearchRequest,
): Promise<ImageSearchResponse> {
  return apiRequest<ImageSearchResponse>('/api/ai/rag/images/search', {
    method: 'POST',
    body: JSON.stringify(request),
  })
}