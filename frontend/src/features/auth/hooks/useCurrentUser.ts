import { useQuery } from '@tanstack/react-query'

import {
  authQueryKey,
  getCurrentUser,
} from '../../../lib/api/auth'

export function useCurrentUser() {
  return useQuery({
    queryKey: authQueryKey,
    queryFn: getCurrentUser,
    retry: false,
    staleTime: 30_000,
  })
}
