import {
  Client,
  type StompSubscription,
} from '@stomp/stompjs'

import {
  API_BASE_URL,
  fetchCsrfToken,
} from '../api/client'

import type {
  UploadProgressEvent,
} from '../../features/files/types/files'

interface UploadProgressCallbacks {
  onConnectionChange?: (connected: boolean) => void
  onError?: (error: Error) => void
}

export interface UploadProgressConnection {
  disconnect: () => Promise<void>
}

function getWebSocketUrl(): string {
  const url = new URL('/ws', API_BASE_URL)

  url.protocol =
    url.protocol === 'https:' ? 'wss:' : 'ws:'

  return url.toString()
}

export async function connectToUploadProgress(
  uploadId: string,
  onEvent: (event: UploadProgressEvent) => void,
  callbacks: UploadProgressCallbacks = {},
): Promise<UploadProgressConnection> {

  const csrf = await fetchCsrfToken()

  const client = new Client({
    brokerURL: getWebSocketUrl(),

    connectHeaders: {
      [csrf.headerName]: csrf.token,
    },

    reconnectDelay: 5000,
    connectionTimeout: 10000,
    heartbeatIncoming: 10000,
    heartbeatOutgoing: 10000,

    debug: () => {},
  })

  let subscription: StompSubscription | undefined
  let settled = false
  let timeoutId: number | undefined

  function clearConnectionTimeout() {
    if (timeoutId !== undefined) {
      window.clearTimeout(timeoutId)
      timeoutId = undefined
    }
  }

  async function disconnect(): Promise<void> {
    client.reconnectDelay = 0

    if (client.connected) {
      subscription?.unsubscribe()
    }

    subscription = undefined

    await client.deactivate()
  }

  return new Promise((resolve, reject) => {

    function failInitialConnection(error: Error) {
      if (settled) return

      settled = true

      clearConnectionTimeout()

      void client.deactivate().finally(() => {
        reject(error)
      })
    }

    timeoutId = window.setTimeout(() => {
      failInitialConnection(
        new Error('WebSocket connection timed out.'),
      )
    }, 12000)

    client.onConnect = () => {
      try {
        // Subscribe to this upload's authorized progress destination.
        subscription = client.subscribe(
          `/topic/uploads/${uploadId}`,
          (message) => {
            try {
              const event = JSON.parse(
                message.body,
              ) as UploadProgressEvent

              if (event.uploadId !== uploadId) return

              onEvent(event)

            } catch {
              callbacks.onError?.(
                new Error('Invalid upload progress event.'),
              )
            }
          },
        )

        callbacks.onConnectionChange?.(true)

        if (!settled) {
          settled = true
          clearConnectionTimeout()

          resolve({ disconnect })
        }

      } catch {
        const error = new Error(
          'Unable to subscribe to upload progress.',
        )

        if (!settled) {
          failInitialConnection(error)
        } else {
          callbacks.onError?.(error)
        }
      }
    }

    client.onWebSocketClose = () => {
      callbacks.onConnectionChange?.(false)

      if (!settled) {
        failInitialConnection(
          new Error('WebSocket closed before subscription.'),
        )
      }
    }

    client.onWebSocketError = () => {
      const error = new Error('WebSocket connection error.')

      if (!settled) {
        failInitialConnection(error)
      } else {
        callbacks.onError?.(error)
      }
    }

    client.onStompError = (frame) => {
      const error = new Error(
        frame.headers.message ||
        frame.body ||
        'STOMP connection rejected.',
      )

      if (!settled) {
        failInitialConnection(error)
      } else {
        callbacks.onError?.(error)
      }
    }

    // STOMP.js 7.5.0 activate() returns void.
    // Synchronous errors are handled with try/catch.
    try {
      client.activate()
    } catch (error) {
      failInitialConnection(
        error instanceof Error
          ? error
          : new Error('Unable to activate WebSocket connection.'),
      )
    }
  })
}
