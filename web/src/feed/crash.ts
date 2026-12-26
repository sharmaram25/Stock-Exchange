import type { Recovery, SnapshotMessage } from './messages'

/**
 * One crash as seen from this browser. The hash from before the crash is kept here, not on the server, so
 * the comparison afterwards is not something the server could simply claim.
 */
export interface Crash {
  processId: string
  /** The leader that was killed, or 0 without a cluster. */
  machine: number
  /** Whether the other machines were killed with it. */
  all: boolean
  sequence: number
  hash: string
  at: number
  /** Whoever answered next, and after how long. */
  next: { machine: number; term: number; downMillis: number; recovery: Recovery } | null
  /** What the state at the same command is now. */
  now: { sequence: number; hash: string } | null
}

/** Notes who answers after a crash. In a cluster it still has to be asked for its state at that command. */
export function carryOn(crash: Crash | null, snapshot: SnapshotMessage, at: number): Crash | null {
  if (!crash || crash.next || snapshot.processId === crash.processId) return crash
  const { machine, term, recovery } = snapshot
  return {
    ...crash,
    next: { machine, term, recovery, downMillis: at - crash.at },
    now: machine ? null : { sequence: recovery.lastSequence, hash: recovery.hash },
  }
}

export function verdict(crash: Crash): 'waiting' | 'match' | 'mismatch' {
  if (!crash.now) return 'waiting'
  return crash.now.hash === crash.hash && crash.now.sequence === crash.sequence ? 'match' : 'mismatch'
}
