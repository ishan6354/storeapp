import { useQuery } from '@tanstack/react-query'

import {
  aiJobsQueryKey,
  listAiJobs,
  getAiJob,
} from '../../../lib/api/ai'

export function useAiJobs(page: number, size = 20) {
  return useQuery({
    queryKey: [...aiJobsQueryKey, page, size],

    queryFn: () => listAiJobs(page, size),

    staleTime: 5000,

    retry: false,

    // Poll while public jobs are being processed.
    refetchInterval: (query) => {
      const jobs = query.state.data?.content ?? []

      const hasActiveJobs = jobs.some(
        (job) =>
          job.status === 'QUEUED' ||
          job.status === 'RUNNING' ||
          job.status === 'CANCELLING',
      )

      return hasActiveJobs ? 3000 : false
    },
  })
}

export function useAiJob(jobId: string | null) {
  return useQuery({
    queryKey: [...aiJobsQueryKey, 'detail', jobId],

    queryFn: () => getAiJob(jobId!),

    enabled: Boolean(jobId),

    staleTime: 0,

    retry: false,

    refetchInterval: (query) => {
      const status = query.state.data?.status

      return (
        status === 'QUEUED' ||
        status === 'RUNNING' ||
        status === 'CANCELLING'
      )
        ? 3000
        : false
    },
  })
}
