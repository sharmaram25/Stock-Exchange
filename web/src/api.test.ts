import { describe, expect, it, vi } from 'vitest'
import { ApiError, untilAnswered } from './api'
import { parsePrice, parseQuantity } from './money'

describe('untilAnswered', () => {
  const fast = { pause: 0 }

  it('repeats with the same key until there is an answer', async () => {
    const keys: string[] = []
    const onRetry = vi.fn()
    const answer = await untilAnswered(async (key) => {
      keys.push(key)
      if (keys.length === 1) throw new TypeError('connection lost')
      if (keys.length === 2) throw new ApiError(504, 'UNKNOWN_OUTCOME', '')
      return 'done'
    }, onRetry, fast)
    expect(answer).toBe('done')
    expect(new Set(keys).size).toBe(1)
    expect(onRetry).toHaveBeenCalledTimes(2)
  })

  it('does not repeat a refusal', async () => {
    const attempt = vi.fn(async () => { throw new ApiError(422, 'INSUFFICIENT_CASH', 'No') })
    await expect(untilAnswered(attempt, () => {}, fast)).rejects.toThrow('No')
    expect(attempt).toHaveBeenCalledTimes(1)
  })
})

describe('parsing', () => {
  it('reads prices exactly', () => {
    expect(parsePrice('142.5')).toBe(14250)
    expect(parsePrice('0.07')).toBe(7)
    expect(parsePrice('1.005')).toBeNull()
    expect(parsePrice('1e5')).toBeNull()
    expect(parsePrice('-1')).toBeNull()
  })
  it('accepts whole quantities only', () => {
    expect(parseQuantity('10')).toBe(10)
    expect(parseQuantity('1.5')).toBeNull()
    expect(parseQuantity('')).toBeNull()
  })
})
