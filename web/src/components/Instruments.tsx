import type { Book } from '../feed/market'
import { formatPrice } from '../money'

export function Instruments({ books, selected, onSelect }: {
  books: readonly Book[]; selected: number; onSelect: (index: number) => void
}) {
  return (
    <nav className="instruments" aria-label="Instruments">
      {books.map((book, index) => {
        const change = ((book.lastPrice - book.openingPrice) / book.openingPrice) * 100
        return (
          <button key={book.symbol} aria-current={index === selected} onClick={() => onSelect(index)}>
            <span className="symbol">{book.symbol}</span>
            <span className="last">{formatPrice(book.lastPrice)}</span>
            <span className="name">{book.name}</span>
            {book.halt ? <span className="change paused">Paused</span> : <span className="change" title="Since listing">
              <span aria-hidden="true">{change > 0 ? '▲' : change < 0 ? '▼' : ''}</span>
              {change > 0 ? '+' : ''}{change.toFixed(2)}%
            </span>}
          </button>
        )
      })}
    </nav>
  )
}
