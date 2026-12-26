import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { api, type Candle } from '../api'
import type { Book } from '../feed/market'
import { formatCount, formatPrice, formatTime } from '../money'
import { fillCandles, ticks } from './chart-data'

const SLOTS_AT_LEAST = 45
const AXIS = 58
const TIMES = 20
const INTERVALS = [
  { seconds: 5, label: '5s' },
  { seconds: 60, label: '1m' },
  { seconds: 300, label: '5m' },
]

export function Chart({ book, processId }: { book: Book; processId: string }) {
  const [seconds, setSeconds] = useState(5)
  const [history, setHistory] = useState<Candle[]>([])
  const [unavailable, setUnavailable] = useState(false)
  const [asTable, setAsTable] = useState(false)
  const [cursor, setCursor] = useState<number | null>(null)
  const [size, setSize] = useState({ width: 600, height: 300 })
  const frame = useRef<HTMLDivElement>(null)

  useEffect(() => {
    let current = true
    const load = () =>
      api.candles(book.symbol, seconds).then(
        (candles) => {
          if (!current) return
          setHistory(candles)
          setUnavailable(false)
        },
        () => current && setUnavailable(true),
      )
    void load()
    const timer = setInterval(load, 4_000)
    return () => {
      current = false
      clearInterval(timer)
    }
  }, [book.symbol, seconds, processId])

  useLayoutEffect(() => {
    const observer = new ResizeObserver(([entry]) => {
      const { width, height } = entry!.contentRect
      if (width > 0) setSize({ width, height })
    })
    observer.observe(frame.current!)
    return () => observer.disconnect()
  }, [])

  const count = Math.max(1, Math.floor((size.width - AXIS) / 9))
  const candles = fillCandles(history, book.trades, seconds, count, Date.now())
  const shown = candles[Math.min(cursor ?? candles.length - 1, candles.length - 1)]

  return (
    <section className="chart" aria-label={`${book.symbol} price chart`}>
      <div className="chart-head">
        <h2>
          {book.symbol} <span className="name">{book.name}</span>
        </h2>
        <p className="headline-price">{formatPrice(book.lastPrice)}</p>
        <div className="choices" role="group" aria-label="Candle length">
          {INTERVALS.map((interval) => (
            <button
              key={interval.seconds}
              aria-pressed={interval.seconds === seconds}
              onClick={() => {
                setSeconds(interval.seconds)
                setHistory([])
                setCursor(null)
              }}
            >
              {interval.label}
            </button>
          ))}
          <button aria-pressed={asTable} onClick={() => setAsTable(!asTable)}>Table</button>
        </div>
      </div>
      <p className="readout">
        {shown ? (
          <>
            <span>{formatTime(shown.time)}</span>
            <span>Open <b>{formatPrice(shown.open)}</b></span>
            <span>High <b>{formatPrice(shown.high)}</b></span>
            <span>Low <b>{formatPrice(shown.low)}</b></span>
            <span>Close <b>{formatPrice(shown.close)}</b></span>
            <span>Volume <b>{formatCount(shown.volume)}</b></span>
          </>
        ) : 'Waiting for the first trade'}
        {unavailable && <span className="stale">Price history is catching up</span>}
      </p>
      <div className="plot" ref={frame}>
        {asTable
          ? <CandleTable candles={candles} />
          : <Plot candles={candles} count={count} {...size} seconds={seconds} cursor={cursor} onCursor={setCursor} />}
      </div>
    </section>
  )
}

function Plot({ candles, count, width, height, seconds, cursor, onCursor }: {
  candles: Candle[]; count: number; width: number; height: number; seconds: number
  cursor: number | null; onCursor: (index: number | null) => void
}) {
  if (candles.length === 0) return null
  const right = width - AXIS
  // A young market has few candles, so they start wide and narrow down as more arrive.
  const slot = Math.max(9, Math.min(16, right / Math.max(SLOTS_AT_LEAST, candles.length)))
  const body = Math.round(slot * 0.6)
  const priceBottom = Math.round((height - TIMES) * 0.8)
  const volumeTop = priceBottom + 8
  const volumeBottom = height - TIMES

  let low = Math.min(...candles.map((c) => c.low))
  let high = Math.max(...candles.map((c) => c.high))
  const margin = Math.max(2, (high - low) * 0.08)
  low -= margin
  high += margin
  const y = (price: number) => ((high - price) / (high - low)) * priceBottom
  const x = (index: number) => right - (candles.length - index) * slot + slot / 2
  const mostVolume = Math.max(1, ...candles.map((c) => c.volume))
  const last = candles.at(-1)!

  // A label on round times only, far enough apart to read.
  const every = seconds * 1_000 * niceSpacing(90 / slot)
  const move = (by: number) =>
    onCursor(Math.max(0, Math.min(candles.length - 1, (cursor ?? candles.length - 1) + by)))

  return (
    <svg
      width={width}
      height={height}
      tabIndex={0}
      role="img"
      aria-label={`${count} candles, last price ${formatPrice(last.close)}. Use the arrow keys to read each candle, or the Table button for a table.`}
      onPointerMove={(event) => {
        const offset = event.clientX - event.currentTarget.getBoundingClientRect().left
        const index = candles.length - Math.ceil((right - offset) / slot)
        onCursor(index >= 0 && index < candles.length ? index : null)
      }}
      onPointerLeave={() => onCursor(null)}
      onBlur={() => onCursor(null)}
      onKeyDown={(event) => {
        const by = { ArrowLeft: -1, ArrowRight: 1 }[event.key]
        if (by) {
          event.preventDefault()
          move(by)
        }
      }}
    >
      {ticks(low, high, Math.max(2, Math.floor(priceBottom / 48))).map((price) => (
        <g key={price}>
          <line className="grid" x1={0} x2={right} y1={y(price)} y2={y(price)} />
          {Math.abs(y(price) - y(last.close)) > 14 && y(price) > 6 && (
            <text className="axis" x={right + 6} y={y(price) + 4}>{formatPrice(price)}</text>
          )}
        </g>
      ))}
      {candles.map((candle, i) => candle.time % every === 0 && x(i) > 24 && x(i) < right - 20 && (
        <text key={candle.time} className="axis" x={x(i)} y={height - 5} textAnchor="middle">
          {formatTime(candle.time).slice(0, seconds < 60 ? 8 : 5)}
        </text>
      ))}
      {cursor !== null && cursor < candles.length && (
        <line className="crosshair" x1={x(cursor)} x2={x(cursor)} y1={0} y2={volumeBottom} />
      )}
      {candles.map((candle, i) => {
        const rising = candle.close >= candle.open
        const top = y(Math.max(candle.open, candle.close))
        const thickness = Math.max(1, y(Math.min(candle.open, candle.close)) - top)
        const flat = candle.high === candle.low
        const volume = (candle.volume / mostVolume) * (volumeBottom - volumeTop)
        return (
          <g key={candle.time} className={flat ? 'flat' : rising ? 'rising' : 'falling'}>
            {!flat && <line x1={x(i)} x2={x(i)} y1={y(candle.high)} y2={y(candle.low)} />}
            <rect x={x(i) - body / 2} y={top} width={body} height={thickness} />
            {candle.volume > 0 && (
              <rect className="volume" x={x(i) - body / 2} y={volumeBottom - volume} width={body} height={volume} />
            )}
          </g>
        )
      })}
      <line className="last-line" x1={0} x2={right} y1={y(last.close)} y2={y(last.close)} />
      <rect className="last-tag" x={right} y={y(last.close) - 9} width={AXIS} height={18} />
      <text className="last-text" x={right + 6} y={y(last.close) + 4}>{formatPrice(last.close)}</text>
      <text className="axis" x={right + 6} y={volumeBottom - 2}>Volume</text>
      <line className="baseline" x1={0} x2={right} y1={volumeBottom} y2={volumeBottom} />
    </svg>
  )
}

/** How many candles apart time labels are, so that they fall on round times. */
const niceSpacing = (least: number) => [6, 12, 24, 60].find((spacing) => spacing >= least) ?? 60

function CandleTable({ candles }: { candles: Candle[] }) {
  return (
    <div className="scroll" tabIndex={0} role="region" aria-label="Candles">
      <table>
        <thead>
          <tr><th>Time</th><th>Open</th><th>High</th><th>Low</th><th>Close</th><th>Volume</th></tr>
        </thead>
        <tbody>
          {candles.toReversed().map((candle) => (
            <tr key={candle.time}>
              <td>{formatTime(candle.time)}</td>
              <td>{formatPrice(candle.open)}</td>
              <td>{formatPrice(candle.high)}</td>
              <td>{formatPrice(candle.low)}</td>
              <td>{formatPrice(candle.close)}</td>
              <td>{formatCount(candle.volume)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}
