import { expect, test } from 'vitest'
import { type ClusterState, EMPTY, fromLeader, hasMajority, type Machine, observe } from './cluster'

const machine = (id: number, change: Partial<Machine> = {}): Machine =>
  ({ id, running: true, cut: false, role: 'FOLLOWER', sequence: 10, behind: 0, ...change })
const texts = (state: ClusterState) => state.events.map(({ text }) => text)

test('tells the story of a takeover', () => {
  let state = observe(EMPTY, [machine(1, { role: 'LEADER' }), machine(2), machine(3)], 1, 4, 1_000)
  expect(texts(state)).toEqual(['Machine 1 leads in term 4.'])
  state = observe(state, [machine(1, { running: false, role: 'LEADER' }), machine(2), machine(3)], 0, 4, 2_000)
  state = observe(state, [machine(1, { running: false }), machine(2, { role: 'CANDIDATE' }), machine(3)], 0, 4, 2_700)
  state = observe(state, [machine(1, { running: false }), machine(2, { role: 'LEADER' }), machine(3)], 2, 5, 2_900)
  state = observe(state, [machine(1), machine(2, { role: 'LEADER' }), machine(3)], 2, 5, 6_000)
  expect(texts(state).reverse()).toEqual([
    'Machine 1 leads in term 4.',
    'Machine 1, the leader, is gone.',
    'Machine 2 asks the others for votes.',
    'Machine 2 leads in term 5 after 0.9 s without a leader.',
    'Machine 1 is back and reads its log.',
  ])
})

test('says when there is no majority', () => {
  const healthy = observe(EMPTY, [machine(1, { role: 'LEADER' }), machine(2), machine(3)], 1, 1, 0)
  const alone = [machine(1, { role: 'LEADER' }), machine(2, { running: false }), machine(3, { cut: true })]
  expect(hasMajority(alone)).toBe(false)
  expect(texts(observe(healthy, alone, 1, 1, 5))[0]).toMatch(/^No majority/)
})

test('repeats nothing while nothing changes', () => {
  const machines = [machine(1, { role: 'LEADER' }), machine(2), machine(3)]
  const once = observe(EMPTY, machines, 1, 1, 0)
  expect(observe(once, machines, 1, 1, 9).events).toBe(once.events)
})

test('understands what a server says', () => {
  expect(fromLeader({
    self: 2, role: 'LEADER', leads: true, term: 3, leader: 2, logBytes: 900, sequence: 12,
    others: [{ id: 1, reachable: true, behind: 40 }, { id: 3, reachable: false, behind: -1 }],
  })).toEqual([
    machine(1, { sequence: 0, behind: 40 }),
    machine(2, { role: 'LEADER', sequence: 12 }),
    machine(3, { running: false, sequence: 0, behind: null }),
  ])
})
