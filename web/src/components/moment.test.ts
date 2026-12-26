import { describe as group, expect, it } from 'vitest'
import type { Moment, Step } from '../api'
import { describe, outcome } from './moment'

const step: Step = {
  kind: 'PLACE', who: 'maker-1', symbol: 'NIMBLO', side: 'BUY', type: 'LIMIT', price: 14_235, quantity: 1_200,
  order: 7, accepted: true, reason: 'NONE', filled: 0, resting: 1_200,
}
const moment = (change: Partial<Step>, trades = 0) =>
  ({ command: { ...step, ...change }, trades: Array(trades).fill({}) }) as unknown as Moment

group('a past command in words', () => {
  it('says who did what', () => {
    expect(describe(step)).toBe('Maker-1 sent an order to buy 1,200 NIMBLO at 142.35 or better.')
    expect(describe({ ...step, who: 'you', side: 'SELL', type: 'MARKET' }))
      .toBe('You sent an order to sell 1,200 NIMBLO at the best price.')
    expect(describe({ ...step, kind: 'CANCEL', who: 'a guest' })).toBe('A guest asked to cancel order 7.')
    expect(describe({ ...step, kind: 'LEAD', who: 'machine 2' })).toBe('Machine 2 was elected and leads from here on.')
    expect(describe(null)).toBe('The oldest moment available.')
  })

  it('accounts for every share', () => {
    expect(outcome(moment({}))).toBe('1,200 waiting in the book.')
    expect(outcome(moment({ filled: 200, resting: 1_000 }, 2))).toBe('200 traded in 2 trades; 1,000 waiting in the book.')
    expect(outcome(moment({ filled: 200, resting: 0, reason: 'SELF_MATCH' }, 1)))
      .toBe('200 traded in one trade; 1,000 cancelled, to avoid trading with itself.')
    expect(outcome(moment({ accepted: false, reason: 'INSUFFICIENT_CASH' }))).toBe('Refused: not enough cash.')
  })
})
