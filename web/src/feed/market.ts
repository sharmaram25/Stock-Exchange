import type { AccountMessage, Fill, Halt, Level, Message, Recovery, Side, Trade } from './messages'

export interface Book {
  instrument: number
  symbol: string
  name: string
  lastPrice: number
  openingPrice: number
  /** By price. */
  bids: ReadonlyMap<number, Level>
  asks: ReadonlyMap<number, Level>
  /** Newest first. */
  trades: readonly Trade[]
  halt: Halt | null
}

export interface Market {
  sequence: number
  processId: string
  /** The leader of the cluster, or 0 without one. */
  machine: number
  recovery: Recovery
  books: readonly Book[]
  account: AccountMessage | null
  accountClosed: boolean
  /** The guest's own fills in this browser session, newest first. */
  fills: readonly Fill[]
}

const RECENT = 40

/**
 * Applies one message. Returns 'gap' if an earlier message was missed: the caller must then ask for a new
 * snapshot, because applying anything more would show a book that never existed.
 */
export function apply(market: Market | null, message: Message): Market | 'gap' | null {
  if (message.type === 'snapshot') {
    return {
      sequence: message.sequence,
      processId: message.processId,
      machine: message.machine,
      recovery: message.recovery,
      books: message.books.map((book) => ({
        ...book,
        bids: new Map(book.bids.map((level) => [level.price, level])),
        asks: new Map(book.asks.map((level) => [level.price, level])),
        trades: message.trades.filter((trade) => trade.instrument === book.instrument).slice(0, RECENT),
      })),
      account: market?.account ?? null,
      accountClosed: market?.accountClosed ?? false,
      fills: market?.fills ?? [],
    }
  }
  if (!market) return null

  switch (message.type) {
    case 'update':
      if (message.previous !== market.sequence) return 'gap'
      return { ...market, sequence: message.sequence, books: market.books.map((book) => update(book, message)) }
    case 'heartbeat':
      return message.sequence === market.sequence ? market : 'gap'
    case 'account': {
      const known = new Set(market.fills.map((fill) => `${fill.tradeId}/${fill.order}`))
      const fresh = message.fills.filter((fill) => !known.has(`${fill.tradeId}/${fill.order}`)).reverse()
      return { ...market, account: message, accountClosed: false, fills: [...fresh, ...market.fills].slice(0, RECENT) }
    }
    case 'accountClosed':
      return { ...market, account: null, accountClosed: market.account !== null, fills: [] }
    case 'crashing':
      return market
  }
}

function update(book: Book, message: Extract<Message, { type: 'update' }>): Book {
  const levels = message.levels.filter((level) => level.instrument === book.instrument)
  const trades = message.trades.filter((trade) => trade.instrument === book.instrument)
  const halt = message.halts.find((change) => change.instrument === book.instrument)
  if (levels.length === 0 && trades.length === 0 && !halt) return book

  const sides: Record<Side, Map<number, Level>> = { BUY: new Map(book.bids), SELL: new Map(book.asks) }
  for (const { side, price, quantity, orders } of levels) {
    if (quantity === 0) sides[side].delete(price)
    else sides[side].set(price, { price, quantity, orders })
  }
  return {
    ...book,
    bids: sides.BUY,
    asks: sides.SELL,
    lastPrice: trades.at(-1)?.price ?? book.lastPrice,
    halt: halt ? (halt.ends ? halt : null) : book.halt,
    trades: trades.length ? [...trades.toReversed(), ...book.trades].slice(0, RECENT) : book.trades,
  }
}

/** Levels best price first. */
export function ladder(book: Book, side: Side): Level[] {
  return side === 'BUY'
    ? [...book.bids.values()].sort((a, b) => b.price - a.price)
    : [...book.asks.values()].sort((a, b) => a.price - b.price)
}

/** What a market order would fill right now, and what it would cost or raise. */
export function estimate(book: Book, side: Side, quantity: number): { filled: number; value: number } {
  let filled = 0
  let value = 0
  for (const level of ladder(book, side === 'BUY' ? 'SELL' : 'BUY')) {
    const take = Math.min(quantity - filled, level.quantity)
    filled += take
    value += take * level.price
    if (filled === quantity) break
  }
  return { filled, value }
}
