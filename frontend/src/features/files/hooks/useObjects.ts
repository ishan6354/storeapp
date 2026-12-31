import {
  useMutation,
  useQuery,
  useQueryClient,
} from '@tanstack/react-query'

import {
  getObjectAvailability,
  listObjects,
  objectAvailabilityQueryKey,
  objectQueryKey,
  uploadObject,
} from '../../../lib/api/objects'

// ------------------------------------------------------------
// OBJECT LISTING
// ------------------------------------------------------------

export function useObjects(page: number, size = 20) {
  return useQuery({
    queryKey: [...objectQueryKey, page, size],

    queryFn: () => listObjects(page, size),

    staleTime: 15_000,

    retry: false,

    placeholderData: (previousData) => previousData,
  })
}

// ------------------------------------------------------------
// SINGLE-REQUEST OBJECT UPLOAD
// ------------------------------------------------------------

export function useUploadObject() {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: uploadObject,

    onSuccess: async () => {
      await queryClient.invalidateQueries({
        queryKey: objectQueryKey,
      })
    },
  })
}

// ------------------------------------------------------------
// OBJECT AVAILABILITY
// ------------------------------------------------------------

export function useObjectAvailability(objectId: string | null) {
  return useQuery({
    queryKey: [...objectAvailabilityQueryKey, objectId],

    queryFn: () => {
      if (!objectId) {
        throw new Error('An object ID is required.')
      }

      return getObjectAvailability(objectId)
    },

    enabled: Boolean(objectId),

    staleTime: 10_000,

    retry: false,
  })
}