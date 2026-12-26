import { useEffect, useState } from 'react'
import { api, ApiError, type PastOrder } from '../api'
import type { Book } from '../feed/market'
import type { AccountMessage, OpenOrder } from '../feed/messages'
import { formatCount, formatPrice, formatTime } from '../money'

export function Orders({ books, account, signedIn }: {
  books: readonly Book[]; account: AccountMessage | null; signedIn: boolean
}) {
  const [tab, setTab] = useState<'open' | 'history'>('open')
  const open = account?.orders ?? []
  return (
    <section className="orders" aria-label="My orders">
      <div className="orders-head">
        <h2>My orders</h2>
        <div className="choices" role="group" aria-label="Which orders">
          <button aria-pressed={tab === 'open'} onClick={() => setTab('open')}>Open ({open.length})</button>
          <button aria-pressed={tab === 'history'} onClick={() => setTab('history')}>History</button>
        </div>
      </div>
      <div className="scroll" tabIndex={0} role="region" aria-label="Order list">
        {!signedIn
          ? <p className="empty">Your orders will appear here once you start trading.</p>
          : tab === 'open'
            ? <OpenOrders orders={open} books={books} />
            : <History changedAt={account?.sequence ?? 0} />}
      </div>
    </section>
  )
}

function OpenOrders({ orders, books }: { orders: OpenOrder[]; books: readonly Book[] }) {
  if (orders.length === 0) {
    return <p className="empty">No open orders. A limit order away from the market price will wait here.</p>
  }
  return (
    <table>
      <thead>
        <tr><th>Order</th><th>Symbol</th><th>Side</th><th>Price</th><th>Filled</th><th><span className="hidden">Cancel</span></th></tr>
      </thead>
      <tbody>
        {orders.toReversed().map((order) => (
          <tr key={order.id}>
            <td>{order.id}</td>
            <td>{books[order.instrument]!.symbol}</td>
            <SideCell side={order.side} />
            <td>{formatPrice(order.price)}</td>
            <td>{formatCount(order.quantity - order.remaining)} of {formatCount(order.quantity)}</td>
            <td><Cancel id={order.id} /></td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function Cancel({ id }: { id: number }) {
  const [state, setState] = useState('Cancel')
  return (
    <button
      className="quiet"
      disabled={state === 'Cancelling'}
      aria-label={`Cancel order ${id}`}
      onClick={() => {
        setState('Cancelling')
        api.cancel(id, () => {}).catch((error) =>
          setState(error instanceof ApiError && error.status === 404 ? 'Already closed' : 'Try again'))
      }}
    >
      {state}
    </button>
  )
}

const REASONS: Record<string, string> = {
  REQUESTED: 'Cancelled',
  SELF_MATCH: 'Cancelled: own order',
  NO_LIQUIDITY: 'Cancelled: nobody left to trade with',
}

function History({ changedAt }: { changedAt: number }) {
  const [orders, setOrders] = useState<PastOrder[] | null>(null)
  const [problem, setProblem] = useState('')

  // The database follows the exchange with a short delay, so look again a moment after each change.
  useEffect(() => {
    let current = true
    const load = () => api.pastOrders().then(
      (loaded) => {
        if (!current) return
        setOrders(loaded)
        setProblem('')
      },
      (error) => current && setProblem(error instanceof ApiError ? error.message : 'History is not reachable.'),
    )
    void load()
    const again = setTimeout(load, 600)
    return () => {
      current = false
      clearTimeout(again)
    }
  }, [changedAt])

  if (problem) return <p className="empty">{problem}</p>
  if (!orders) return <p className="empty">Loading</p>
  if (orders.length === 0) return <p className="empty">Nothing yet.</p>
  return (
    <table>
      <thead>
        <tr><th>Order</th><th>Time</th><th>Symbol</th><th>Side</th><th>Type</th><th>Average</th><th>Filled</th><th>Status</th></tr>
      </thead>
      <tbody>
        {orders.map((order) => (
          <tr key={order.id}>
            <td>{order.id}</td>
            <td>{formatTime(order.time)}</td>
            <td>{order.symbol}</td>
            <SideCell side={order.side} />
            <td>{order.type === 'MARKET' ? 'Market' : `Limit ${formatPrice(order.price)}`}</td>
            <td>{order.filled > 0 ? formatPrice(order.filledValue / order.filled) : ''}</td>
            <td>{formatCount(order.filled)} of {formatCount(order.quantity)}</td>
            <td>{order.status === 'CANCELLED' ? REASONS[order.reason] ?? 'Cancelled' : order.status === 'FILLED' ? 'Filled' : 'Open'}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function SideCell({ side }: { side: 'BUY' | 'SELL' }) {
  return (
    <td className={side === 'BUY' ? 'buy' : 'sell'}>
      <span className="mark" aria-hidden="true">{side === 'BUY' ? '▲' : '▼'}</span>{side === 'BUY' ? 'Buy' : 'Sell'}
    </td>
  )
}
