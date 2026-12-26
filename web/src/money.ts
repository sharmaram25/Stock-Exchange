/** Prices and cash are whole cents ("ticks") everywhere; only these functions know about dollars. */

const money = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
const whole = new Intl.NumberFormat('en-US')

export const formatPrice = (ticks: number) => money.format(ticks / 100)
export const formatCash = (ticks: number) => `$${money.format(ticks / 100)}`
export const formatCount = (value: number) => whole.format(value)

/** Reads "142.5" as 14250 without going through floating point. Returns null if it is not a price. */
export function parsePrice(text: string): number | null {
  const match = /^\s*(\d{1,9})(?:\.(\d{1,2}))?\s*$/.exec(text)
  if (!match) return null
  return Number(match[1]) * 100 + Number((match[2] ?? '').padEnd(2, '0'))
}

export function parseQuantity(text: string): number | null {
  return /^\s*\d{1,9}\s*$/.test(text) ? Number(text) : null
}

export const formatTime = (epochMillis: number) =>
  new Date(epochMillis).toLocaleTimeString('en-GB', { hour12: false })

/** "at 15:50" today, or "on Sat 2 Jan" later. */
export const formatEnd = (epochMillis: number, now = Date.now()) =>
  epochMillis - now < 24 * 60 * 60 * 1_000
    ? `at ${formatTime(epochMillis).slice(0, 5)}`
    : `on ${new Date(epochMillis).toLocaleDateString('en-GB', { weekday: 'short', day: 'numeric', month: 'short' })}`

/** What trading earned: the difference to someone who kept what every guest starts with and never traded. */
export function tradingResult(total: number, start: { cash: number; shares: number }, prices: readonly number[]): number {
  return total - start.cash - prices.reduce((sum, price) => sum + price * start.shares, 0)
}
