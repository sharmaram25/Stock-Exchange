import type { Candle } from '../api'
import type { Trade } from '../feed/messages'

/**
 * Makes exactly `count` candles ending now. Periods without trades repeat the last price as a flat candle;
 * periods before the first known trade are left out.
 */
export function fillCandles(candles: readonly Candle[], live: readonly Trade[], seconds: number, count: number, now: number): Candle[] {
  const step = seconds * 1_000
  const known = new Map(candles.map((candle) => [candle.time, { ...candle }]))
  // History arrives a moment late, so recent trades still have to stretch the newest candles. Volume is
  // left alone: it cannot be told whether history has already counted them.
  for (const trade of live.toReversed()) {
    const time = trade.time - (trade.time % step)
    const candle = known.get(time)
    if (candle) {
      candle.high = Math.max(candle.high, trade.price)
      candle.low = Math.min(candle.low, trade.price)
      candle.close = trade.price
    } else {
      known.set(time, { time, open: trade.price, high: trade.price, low: trade.price, close: trade.price, volume: 0 })
    }
  }

  const last = now - (now % step)
  const first = last - (count - 1) * step
  let price = [...known.values()].filter((c) => c.time < first).sort((a, b) => b.time - a.time)[0]?.close
  const filled: Candle[] = []
  for (let time = first; time <= last; time += step) {
    const candle = known.get(time)
    if (candle) {
      filled.push(candle)
      price = candle.close
    } else if (price !== undefined) {
      filled.push({ time, open: price, high: price, low: price, close: price, volume: 0 })
    }
  }
  return filled
}

/** Round axis values covering low to high, at most `most` of them. */
export function ticks(low: number, high: number, most: number): number[] {
  const rough = Math.max(1, (high - low) / most)
  const magnitude = 10 ** Math.floor(Math.log10(rough))
  const step = [1, 2, 5, 10].map((m) => m * magnitude).find((s) => s >= rough)!
  const values = []
  for (let value = Math.ceil(low / step) * step; value <= high; value += step) values.push(value)
  return values
}
