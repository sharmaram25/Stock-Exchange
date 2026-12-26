import { describe, expect, it } from 'vitest'
import { type Crash, carryOn, verdict } from './crash'
import { apply, estimate, ladder, type Market } from './market'
import type { Recovery, SnapshotMessage, UpdateMessage } from './messages'

const recovery: Recovery = {
  snapshotSequence: 0, lastSequence: 10, replayed: 10, truncatedBytes: 0, logBytes: 1, millis: 5, hash: 'abc',
}
const snapshot: SnapshotMessage = {
  type: 'snapshot', sequence: 10, processId: 'p1', machine: 0, term: 0, recovery, trades: [],
  books: [{
    instrument: 0, symbol: 'AAA', name: 'A', lastPrice: 100, openingPrice: 100,
    bids: [{ price: 98, quantity: 5, orders: 1 }, { price: 99, quantity: 1, orders: 1 }],
    asks: [{ price: 102, quantity: 4, orders: 1 }, { price: 101, quantity: 2, orders: 1 }],
    halt: null,
  }],
}
const update = (previous: number, sequence: number, extra: Partial<UpdateMessage> = {}): UpdateMessage =>
  ({ type: 'update', previous, sequence, levels: [], trades: [], halts: [], ...extra })
const start = () => apply(null, snapshot) as Market

describe('apply', () => {
  it('pauses and resumes trading', () => {
    const halt = { instrument: 0, ends: 5_000, price: 100, quantity: 7 }
    const paused = apply(start(), update(10, 11, { halts: [halt] })) as Market
    expect(paused.books[0]!.halt).toEqual(halt)
    expect((apply(paused, update(11, 12)) as Market).books[0]!.halt).toEqual(halt)
    const resumed = apply(paused, update(11, 12, { halts: [{ instrument: 0, ends: 0, price: 0, quantity: 0 }] })) as Market
    expect(resumed.books[0]!.halt).toBeNull()
  })

  it('replaces, adds and removes levels', () => {
    const market = apply(start(), update(10, 12, {
      levels: [
        { instrument: 0, side: 'BUY', price: 99, quantity: 0, orders: 0 },
        { instrument: 0, side: 'BUY', price: 97, quantity: 3, orders: 2 },
        { instrument: 0, side: 'SELL', price: 101, quantity: 9, orders: 2 },
      ],
    })) as Market
    expect(ladder(market.books[0]!, 'BUY').map((level) => level.price)).toEqual([98, 97])
    expect(ladder(market.books[0]!, 'SELL')[0]).toEqual({ price: 101, quantity: 9, orders: 2 })
    expect(market.sequence).toBe(12)
  })

  it('reports a gap instead of applying a later update', () => {
    expect(apply(start(), update(11, 12))).toBe('gap')
    expect(apply(start(), { type: 'heartbeat', sequence: 11 })).toBe('gap')
  })

  it('ignores updates that arrive before the first snapshot', () => {
    expect(apply(null, update(10, 11))).toBeNull()
  })

  it('shows the newest trade first and as the last price', () => {
    const trade = (id: number, price: number) =>
      ({ id, instrument: 0, price, quantity: 1, takerSide: 'BUY' as const, time: id })
    const market = apply(start(), update(10, 11, { trades: [trade(1, 101), trade(2, 102)] })) as Market
    expect(market.books[0]!.trades.map((t) => t.id)).toEqual([2, 1])
    expect(market.books[0]!.lastPrice).toBe(102)
  })
})

it('estimates a market order by walking the book', () => {
  expect(estimate(start().books[0]!, 'BUY', 3)).toEqual({ filled: 3, value: 2 * 101 + 102 })
  expect(estimate(start().books[0]!, 'SELL', 100)).toEqual({ filled: 6, value: 99 + 5 * 98 })
})

describe('crash comparison', () => {
  const crash: Crash = {
    processId: 'p1', machine: 0, all: false, sequence: 10, hash: 'abc', at: 1_000, next: null, now: null,
  }

  it('waits for a different process', () => {
    expect(carryOn(crash, snapshot, 2_000)).toBe(crash)
    expect(verdict(crash)).toBe('waiting')
  })

  it('matches only if both hash and sequence are the same', () => {
    const next = { ...snapshot, processId: 'p2' }
    expect(verdict(carryOn(crash, next, 2_000)!)).toBe('match')
    expect(verdict(carryOn({ ...crash, hash: 'abd' }, next, 2_000)!)).toBe('mismatch')
    expect(verdict(carryOn({ ...crash, sequence: 11 }, next, 2_000)!)).toBe('mismatch')
  })

  it('asks a new leader for the same command, whatever happened since', () => {
    const next = { ...snapshot, processId: 'p2', machine: 2, term: 5, sequence: 12 }
    const waiting = carryOn({ ...crash, machine: 1 }, next, 1_900)!
    expect(waiting.next).toMatchObject({ machine: 2, term: 5, downMillis: 900 })
    expect(verdict(waiting)).toBe('waiting')
    expect(verdict({ ...waiting, now: { sequence: 10, hash: 'abc' } })).toBe('match')
    expect(verdict({ ...waiting, now: { sequence: 10, hash: 'abd' } })).toBe('mismatch')
  })
})
