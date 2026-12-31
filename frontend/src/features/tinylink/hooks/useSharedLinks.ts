import {
  useMutation,
  useQuery,
  useQueryClient,
} from '@tanstack/react-query'

import {
  createSharedLink,
  listSharedLinks,
  revokeSharedLink,
  sharedLinksQueryKey,
} from '../../../lib/api/tinylink'

import type {
  CreateSharedLinkRequest,
} from '../types/tinylink'

// ------------------------------------------------------------
// LIST SHARING LINKS
// ------------------------------------------------------------

export function useSharedLinks(objectId: string | null) {
  return useQuery({
    queryKey: [...sharedLinksQueryKey, objectId],

    queryFn: () => {
      if (!objectId) {
        throw new Error('An object ID is required.')
      }

      return listSharedLinks(objectId)
    },

    enabled: Boolean(objectId),

    retry: false,
  })
}

// ------------------------------------------------------------
// CREATE SHARING LINK
// ------------------------------------------------------------

export function useCreateSharedLink(objectId: string) {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: (request: CreateSharedLinkRequest) =>
      createSharedLink(objectId, request),

    onSuccess: async () => {
      await queryClient.invalidateQueries({
        queryKey: [...sharedLinksQueryKey, objectId],
      })
    },
  })
}

// ------------------------------------------------------------
// REVOKE SHARING LINK
// ------------------------------------------------------------

export function useRevokeSharedLink(objectId: string) {
  const queryClient = useQueryClient()

  return useMutation({
    mutationFn: (linkId: string) =>
      revokeSharedLink(objectId, linkId),

    onSuccess: async () => {
      await queryClient.invalidateQueries({
        queryKey: [...sharedLinksQueryKey, objectId],
      })
    },
  })
}