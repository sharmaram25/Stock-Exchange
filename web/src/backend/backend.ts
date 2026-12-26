import type { ClusterState, Comparison } from '../cluster/cluster'

/** The part of a WebSocket the feed uses. */
export interface Socket {
  onmessage: ((event: { data: string }) => void) | null
  onclose: (() => void) | null
  send(text: string): void
  close(): void
}

/** For taking a cluster apart, which only its owner may do. */
export interface ClusterControls {
  subscribe(listener: () => void): () => void
  getState(): ClusterState
  kill(machine: number): void
  start(machine: number): void
  /** Cuts a machine off from the others, or connects it again. It keeps running either way. */
  cut(machine: number, off: boolean): void
  /** Asks every machine for the hash of its state at the same command. */
  compare(): Promise<Comparison>
}

/**
 * What answers this screen. There are two, chosen when building: the server, or the same engine running in
 * workers of this browser.
 */
export interface Backend {
  edition: 'server' | 'browser'
  /** Rejects with a TypeError when there is no answer, like fetch. */
  request(method: string, path: string, body?: unknown, key?: string): Promise<{ status: number; text: string }>
  open(): Socket
  /** Null on the server edition, where the status tells what the leader knows. */
  cluster: ClusterControls | null
}
