import { useMutation, useQueryClient } from '@tanstack/react-query'

import {
  aiJobsQueryKey,
  createAiJob,
} from '../../../lib/api/ai'

import type {
  CreateAiJobRequest,
} from '../types/ai'

export function useCreateAiJob() {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: (request: CreateAiJobRequest) => createAiJob(request),

    onSuccess: async () => {
      await queryClient.invalidateQueries({
        queryKey: aiJobsQueryKey,
      })
    },
  })
}