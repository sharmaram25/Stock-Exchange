import { expect, it } from 'vitest'
import { fillCandles, ticks } from './chart-data'

const candle = (time: number, close: number) => ({ time, open: close, high: close, low: close, close, volume: 5 })
const trade = (time: number, price: number) =>
  ({ id: time, instrument: 0, price, quantity: 1, takerSide: 'BUY' as const, time })

it('repeats the last price through quiet periods and leaves out the time before the first trade', () => {
  const filled = fillCandles([candle(30_000, 100), candle(60_000, 110)], [], 15, 6, 91_000)
  expect(filled.map((c) => [c.time, c.close, c.volume])).toEqual([
    [30_000, 100, 5], [45_000, 100, 0], [60_000, 110, 5], [75_000, 110, 0], [90_000, 110, 0],
  ])
})

it('starts from the last price before the visible range', () => {
  expect(fillCandles([candle(0, 90)], [], 15, 2, 91_000).map((c) => c.close)).toEqual([90, 90])
})

it('stretches the newest candle with trades history has not caught up with', () => {
  const [last] = fillCandles([candle(90_000, 100)], [trade(92_000, 97), trade(91_000, 104)], 15, 1, 93_000)
  expect(last).toEqual({ time: 90_000, open: 100, high: 104, low: 97, close: 97, volume: 5 })
})

it('picks round axis values', () => {
  expect(ticks(14_212, 14_288, 5)).toEqual([14_220, 14_240, 14_260, 14_280])
})
