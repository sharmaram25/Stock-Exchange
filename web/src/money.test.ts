import { expect, test } from 'vitest'
import { tradingResult } from './money'

const start = { cash: 10_000, shares: 10 }

test('a guest who never traded has no result, whatever prices do', () => {
  expect(tradingResult(10_000 + 10 * 500 + 10 * 70, start, [500, 70])).toBe(0)
})

test('selling before a fall is a gain and buying before one is a loss', () => {
  // Sold 10 at 500, now at 400.
  expect(tradingResult(15_000, start, [400])).toBe(1_000)
  // Bought 10 at 500, now at 400.
  expect(tradingResult(5_000 + 20 * 400, start, [400])).toBe(-1_000)
})
