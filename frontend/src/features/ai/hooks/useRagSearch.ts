import { useMutation } from '@tanstack/react-query'

import {
  retrieveRag,
  searchImages,
} from '../../../lib/api/ai'

import type {
  RagRetrievalRequest,
  RagRetrievalResponse,
  ImageSearchRequest,
  ImageSearchResponse,
} from '../types/ai'

// ------------------------------------------------------------
// DOCUMENT RETRIEVAL
// ------------------------------------------------------------

export function useRagRetrieval() {
  return useMutation<
    RagRetrievalResponse,
    Error,
    RagRetrievalRequest
  >({
    mutationFn: retrieveRag,
  })
}

// ------------------------------------------------------------
// IMAGE SEARCH
// ------------------------------------------------------------

export function useImageSearch() {
  return useMutation<
    ImageSearchResponse,
    Error,
    ImageSearchRequest
  >({
    mutationFn: searchImages,
  })
}