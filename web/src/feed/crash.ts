import type { Recovery, SnapshotMessage } from './messages'

/**
 * One crash as seen from this browser. The hash from before the crash is kept here, not on the server, so
 * the comparison afterwards is not something the server could simply claim.
 */
export interface Crash {
  processId: string
  sequence: number
  hash: string
  at: number
  recovered: { recovery: Recovery; downMillis: number } | null
}

/** Compares a snapshot from a new process with what was seen before the crash. */
export function recover(crash: Crash | null, snapshot: SnapshotMessage, now: number): Crash | null {
  if (!crash || crash.recovered || snapshot.processId === crash.processId) return crash
  return { ...crash, recovered: { recovery: snapshot.recovery, downMillis: now - crash.at } }
}

export function verdict(crash: Crash): 'waiting' | 'match' | 'mismatch' {
  if (!crash.recovered) return 'waiting'
  const { hash, lastSequence } = crash.recovered.recovery
  return hash === crash.hash && lastSequence === crash.sequence ? 'match' : 'mismatch'
}
