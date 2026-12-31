import {
    QueryClient,
    QueryClientProvider,
} from '@tanstack/react-query'

import type { PropsWithChildren } from 'react'

// One shared QueryClient for the entire application.
const queryClient = new QueryClient({
    defaultOptions: {
        queries: {
            staleTime: 30_000,
            retry: 1,
            refetchOnWindowFocus: false,
        },
        mutations: {
            retry: false,
        },
    },
})

export function AppProviders({ children }: PropsWithChildren) {
    return (
        <QueryClientProvider client={queryClient}>
            {children}
        </QueryClientProvider>
    )
}