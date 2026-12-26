import type { Book } from '../feed/market'
import { formatCount, formatPrice, formatTime } from '../money'

export function Trades({ book }: { book: Book }) {
  return (
    <section className="trades" aria-label="Recent trades">
      <h2>Recent trades</h2>
      <div className="scroll" tabIndex={0} role="region" aria-label="Trade list">
        <table>
          <thead><tr><th>Time</th><th>Price</th><th>Shares</th><th>Started by</th></tr></thead>
          <tbody>
            {book.trades.map((trade) => (
              <tr key={trade.id} className={trade.takerSide === 'BUY' ? 'buy' : 'sell'}>
                <td>{formatTime(trade.time)}</td>
                <td>{formatPrice(trade.price)}</td>
                <td>{formatCount(trade.quantity)}</td>
                <td><span className="mark" aria-hidden="true">{trade.takerSide === 'BUY' ? '▲' : '▼'}</span>{trade.takerSide === 'BUY' ? 'Buyer' : 'Seller'}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {book.trades.length === 0 && <p className="empty">No trades since the server started.</p>}
      </div>
    </section>
  )
}
