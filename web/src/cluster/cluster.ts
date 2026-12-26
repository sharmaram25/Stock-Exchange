export type Role = 'LEADER' | 'FOLLOWER' | 'CANDIDATE'

/** The cluster as one machine sees it. Only the leader knows about the others. */
export interface ClusterStatus {
  self: number; role: Role; leads: boolean; term: number; leader: number; logBytes: number
  /** The last command this machine has applied. */
  sequence: number
  others: { id: number; reachable: boolean; behind: number }[]
}

export interface Machine {
  id: number
  running: boolean
  /** Running, but the others cannot reach it. */
  cut: boolean
  role: Role
  sequence: number
  /** Bytes of the leader's log that it lacks, or null if nobody knows. */
  behind: number | null
}

export interface ClusterEvent { id: number; at: number; text: string }

export interface ClusterState {
  machines: readonly Machine[]
  /** 0 while there is none. */
  leader: number
  term: number
  /** Newest first. */
  events: readonly ClusterEvent[]
  leaderless: number | null
}

export interface Comparison { sequence: number; hashes: ReadonlyMap<number, string> }

export const EMPTY: ClusterState = { machines: [], leader: 0, term: 0, events: [], leaderless: null }
const KEPT_EVENTS = 40
let lastEvent = 0

export function withEvent(state: ClusterState, text: string, now: number): ClusterState {
  return { ...state, events: [{ id: ++lastEvent, at: now, text }, ...state.events].slice(0, KEPT_EVENTS) }
}

const connected = (machines: readonly Machine[]) => machines.filter((machine) => machine.running && !machine.cut).length
export const hasMajority = (machines: readonly Machine[]) => connected(machines) * 2 > machines.length

/** Moves on to what is known now, and writes down what has happened since. */
export function observe(before: ClusterState, machines: readonly Machine[], leader: number, term: number, now: number): ClusterState {
  const known = before.machines.length > 0
  const leaderless = leader ? null : before.leaderless ?? (before.leader ? now : null)
  let after: ClusterState = { ...before, machines, leader, term: Math.max(term, before.term), leaderless }
  const say = (text: string) => { after = withEvent(after, text, now) }

  if (known) {
    for (const machine of machines) {
      const was = before.machines.find(({ id }) => id === machine.id)
      if (!was) continue
      const name = `Machine ${machine.id}`
      if (was.running && !machine.running) say(`${name}${was.role === 'LEADER' ? ', the leader,' : ''} is gone.`)
      if (!was.running && machine.running) say(`${name} is back and reads its log.`)
      if (!was.cut && machine.cut) say(`${name}${was.role === 'LEADER' ? ', the leader,' : ''} is cut off from the others.`)
      if (was.cut && !machine.cut) say(`${name} can reach the others again.`)
      if (was.role !== 'CANDIDATE' && machine.role === 'CANDIDATE' && !machine.cut) say(`${name} asks the others for votes.`)
    }
    if (hasMajority(before.machines) && !hasMajority(machines)) say('No majority is left, so orders have to wait. Bring a machine back.')
  }
  if (leader && leader !== before.leader) {
    const gap = before.leaderless === null ? '' : ` after ${((now - before.leaderless) / 1_000).toFixed(1)} s without a leader`
    say(`Machine ${leader} leads in term ${term}${gap}.`)
  }
  return after
}

/** What the leader on a server reports, in the same form. */
export function fromLeader(status: ClusterStatus): Machine[] {
  const self: Machine = { id: status.self, running: true, cut: false, role: status.role, sequence: status.sequence, behind: 0 }
  const others = status.others.map(({ id, reachable, behind }): Machine => ({
    id, running: reachable, cut: false, role: 'FOLLOWER', sequence: 0, behind: behind < 0 ? null : behind,
  }))
  return [self, ...others].sort((a, b) => a.id - b.id)
}
