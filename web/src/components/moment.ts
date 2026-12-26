import type { Moment, Step } from '../api'
import { formatCount, formatPrice } from '../money'

const REASONS: Record<string, string> = {
  INSUFFICIENT_CASH: 'not enough cash',
  INSUFFICIENT_SHARES: 'not enough shares',
  UNKNOWN_ORDER: 'the order was already gone',
  UNKNOWN_ACCOUNT: 'the account was closed',
  COMMAND_LIMIT: 'no orders left in this session',
  HALTED: 'trading was paused',
  TOO_EARLY: 'the pause was not over',
  KEY_REUSED: 'the key was used before',
}

const DROPPED: Record<string, string> = {
  SELF_MATCH: 'to avoid trading with itself',
  HALTED: 'because trading paused',
}

/** One command in words. */
export function describe(step: Step | null): string {
  if (!step) return 'The oldest moment available.'
  const who = step.who ? step.who[0]!.toUpperCase() + step.who.slice(1) : ''
  const order = `${step.side === 'BUY' ? 'buy' : 'sell'} ${formatCount(step.quantity)} ${step.symbol}`
  switch (step.kind) {
    case 'LEAD': return `${who} was elected and leads from here on.`
    case 'LIST': return `${step.symbol} was listed.`
    case 'REOPEN': return `The pause in ${step.symbol} ended with an auction.`
    case 'OPEN': return `${who} joined.`
    case 'CLOSE': return `${who} left, and any open orders were cancelled.`
    case 'CANCEL': return `${who} asked to cancel order ${formatCount(step.order)}.`
    case 'PLACE': return step.type === 'MARKET'
      ? `${who} sent an order to ${order} at the best price.`
      : `${who} sent an order to ${order} at ${formatPrice(step.price)} or better.`
  }
}

/** What came of it. */
export function outcome({ command, trades }: Moment): string {
  if (!command) return ''
  if (!command.accepted) return `Refused: ${REASONS[command.reason] ?? 'not valid'}.`
  if (command.kind === 'REOPEN') {
    const shares = trades.reduce((sum, trade) => sum + trade.quantity, 0)
    return shares ? `${formatCount(shares)} traded at ${formatPrice(trades[0]!.price)}, one price for everyone.` : 'Nothing crossed, so nothing traded.'
  }
  if (command.kind !== 'PLACE') return 'Done.'
  const parts: string[] = []
  if (command.filled > 0) {
    parts.push(`${formatCount(command.filled)} traded in ${trades.length === 1 ? 'one trade' : `${formatCount(trades.length)} trades`}`)
  }
  if (command.resting > 0) parts.push(`${formatCount(command.resting)} waiting in the book`)
  const dropped = command.quantity - command.filled - command.resting
  if (dropped > 0) {
    parts.push(`${formatCount(dropped)} cancelled, ${DROPPED[command.reason] ?? 'nothing left to trade with'}`)
  }
  const text = parts.join('; ')
  return `${text[0]?.toUpperCase() ?? ''}${text.slice(1)}.`
}
