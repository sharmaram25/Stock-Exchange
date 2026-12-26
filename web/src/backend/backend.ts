/** The part of a WebSocket the feed uses. */
export interface Socket {
  onmessage: ((event: { data: string }) => void) | null
  onclose: (() => void) | null
  send(text: string): void
  close(): void
}

/**
 * What answers this screen. There are two, chosen when building: the server, or the same engine running in
 * a worker of this browser.
 */
export interface Backend {
  edition: 'server' | 'browser'
  /** Rejects with a TypeError when there is no answer, like fetch. */
  request(method: string, path: string, body?: unknown, key?: string): Promise<{ status: number; text: string }>
  open(): Socket
}
