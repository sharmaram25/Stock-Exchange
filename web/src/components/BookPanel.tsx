import { type KeyboardEvent, useRef, useState } from 'react'
import { type Book, ladder } from '../feed/market'
import type { Level, OpenOrder, Side } from '../feed/messages'
import { formatCount, formatPrice } from '../money'
import { Halt } from './Halt'

const ROWS = 9

interface Row extends Level { side: Side; total: number; mine: boolean }

/** The best levels of both sides. One tab stop: arrow keys move between prices, Enter copies one to the ticket. */
export function BookPanel({ book, mine, onPick }: { book: Book; mine: OpenOrder[]; onPick: (price: number) => void }) {
  const own = new Set(mine.filter((o) => o.instrument === book.instrument).map((o) => `${o.side}${o.price}`))
  const rows = (side: Side): (Row | null)[] => {
    let total = 0
    const levels: (Row | null)[] = ladder(book, side).slice(0, ROWS).map((level) => {
      total += level.quantity
      return { ...level, side, total, mine: own.has(`${side}${level.price}`) }
    })
    while (levels.length < ROWS) levels.push(null)
    return levels
  }
  const asks = rows('SELL').reverse()
  const bids = rows('BUY')
  const all = [...asks, ...bids]
  const deepest = Math.max(1, ...all.map((row) => row?.total ?? 0))
  const bestAsk = asks.at(-1)
  const bestBid = bids[0]

  const [active, setActive] = useState(ROWS)
  const list = useRef<HTMLDivElement>(null)
  const move = (event: KeyboardEvent) => {
    const by = { ArrowUp: -1, ArrowDown: 1 }[event.key]
    if (!by) return
    event.preventDefault()
    const next = Math.max(0, Math.min(all.length - 1, active + by))
    setActive(next)
    list.current?.querySelectorAll('button')[next]?.focus()
  }

  const render = (row: Row | null, index: number) => (
    <button
      key={index}
      className={`level ${index < ROWS ? 'ask' : 'bid'}`}
      tabIndex={index === active ? 0 : -1}
      disabled={!row}
      onFocus={() => setActive(index)}
      onClick={() => row && onPick(row.price)}
    >
      {row ? (
        <>
          <span className="bar" style={{ transform: `scaleX(${row.total / deepest})` }} />
          <span className="price">
            {row.mine && <i aria-hidden="true" title="You have an order here">●</i>}
            <span className="hidden">{row.side === 'BUY' ? 'Buyers' : 'Sellers'} at </span>
            {formatPrice(row.price)}
          </span>
          <span>{formatCount(row.quantity)}<span className="hidden"> shares{row.mine && ', including yours'}, total </span></span>
          <span className="total">{formatCount(row.total)}</span>
        </>
      ) : <span className="hidden">Empty level</span>}
    </button>
  )

  return (
    <section className="book" aria-label="Order book">
      <h2>Order book</h2>
      <div className="book-head" aria-hidden="true"><span>Price</span><span>Shares</span><span>Total</span></div>
      <div ref={list} role="group" aria-label="Prices" onKeyDown={move}>
        <p className="side-label ask"><span aria-hidden="true">▼</span> Sellers</p>
        {asks.map(render)}
        {book.halt ? <Halt halt={book.halt} /> : <p className="spread">
          {bestAsk && bestBid ? <>Spread <b>{formatPrice(bestAsk.price - bestBid.price)}</b></> : 'One side is empty'}
        </p>}
        {bids.map((row, i) => render(row, i + ROWS))}
        <p className="side-label bid"><span aria-hidden="true">▲</span> Buyers</p>
      </div>
    </section>
  )
}
