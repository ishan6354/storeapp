import {
  useMutation,
  useQueryClient,
} from '@tanstack/react-query'

import {
  discardAiImagePreview,
  saveAiImagePreview,
} from '../../../lib/api/aiPreviews'

import {
  aiJobsQueryKey,
} from '../../../lib/api/ai'

import {
  objectQueryKey,
} from '../../../lib/api/objects'

// ------------------------------------------------------------
// SAVE GENERATED PREVIEW
// ------------------------------------------------------------

export function useSaveAiImagePreview(jobId: string) {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: saveAiImagePreview,

    onSuccess: async () => {
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: objectQueryKey,
        }),

        queryClient.invalidateQueries({
          queryKey: aiJobsQueryKey,
        }),

        queryClient.invalidateQueries({
          queryKey: [...aiJobsQueryKey, 'detail', jobId],
        }),
      ])
    },
  })
}

// ------------------------------------------------------------
// DISCARD GENERATED PREVIEW
// ------------------------------------------------------------

export function useDiscardAiImagePreview(jobId: string) {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: discardAiImagePreview,

    onSuccess: async () => {
      await queryClient.invalidateQueries({
        queryKey: [...aiJobsQueryKey, 'detail', jobId],
      })
    },
  })
}