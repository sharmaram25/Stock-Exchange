import { type FormEvent, useEffect, useRef, useState } from 'react'
import { api, ApiError } from '../api'
import type { Draft } from '../App'
import { type Book, estimate } from '../feed/market'
import type { AccountMessage, Side } from '../feed/messages'
import { formatCash, formatCount, formatPrice, parsePrice, parseQuantity } from '../money'

type Outcome = { tone: 'busy' | 'good' | 'bad'; text: string } | null

export function Ticket({ book, account, picked }: { book: Book; account: AccountMessage | null; picked: Draft | null }) {
  const [side, setSide] = useState<Side>('BUY')
  const [type, setType] = useState<'MARKET' | 'LIMIT'>('MARKET')
  const [quantityText, setQuantityText] = useState('10')
  const [priceText, setPriceText] = useState(() => formatPlain(book.lastPrice))
  const [outcome, setOutcome] = useState<Outcome>(null)
  const quantityInput = useRef<HTMLInputElement>(null)

  useEffect(() => {
    if (!picked) return
    setType('LIMIT')
    setPriceText(formatPlain(picked.price))
  }, [picked])

  // B and S choose a side from anywhere except a text field.
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement
      if (event.ctrlKey || event.metaKey || event.altKey || target.matches('input[type=text], textarea')) return
      const choice = ({ b: 'BUY', s: 'SELL' } as const)[event.key.toLowerCase()]
      if (!choice) return
      event.preventDefault()
      setSide(choice)
      quantityInput.current?.select()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const quantity = parseQuantity(quantityText)
  const price = parsePrice(priceText)
  const market = type === 'MARKET'
  const fill = estimate(book, side, quantity ?? 0)
  const value = market ? fill.value : (price ?? 0) * (quantity ?? 0)
  const shares = account?.holdings[book.instrument]?.available ?? 0
  const problem = findProblem()

  function findProblem(): string {
    if (!quantity) return 'Enter a whole number of shares.'
    if (!market && !price) return 'Enter a price such as 142.50.'
    if (!account) return ''
    if (side === 'SELL' && quantity > shares) return `You can sell up to ${formatCount(shares)} shares.`
    if (side === 'BUY' && value > account.cash) return `This needs ${formatCash(value)}, more than you have available.`
    return ''
  }

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (problem || !quantity || outcome?.tone === 'busy') return
    const verb = side === 'BUY' ? 'Bought' : 'Sold'
    setOutcome({ tone: 'busy', text: 'Sending' })
    try {
      const answer = await api.place(
        { symbol: book.symbol, side, type, quantity, ...(market ? {} : { price: price! }) },
        () => setOutcome({ tone: 'busy', text: 'No answer yet. Retrying safely: this order can only run once.' }),
      )
      const parts = []
      if (answer.filledQuantity > 0) {
        parts.push(`${verb} ${formatCount(answer.filledQuantity)} at ${formatPrice(answer.filledValue / answer.filledQuantity)}.`)
      }
      if (answer.restingQuantity > 0) parts.push(`${formatCount(answer.restingQuantity)} waiting in the book at ${formatPrice(price!)}.`)
      if (answer.reason === 'SELF_MATCH') parts.push('The rest was cancelled because it would have traded with your own order.')
      if (answer.reason === 'NO_LIQUIDITY') parts.push('The rest was cancelled because nobody was left to trade with.')
      if (answer.reason === 'HALTED') parts.push('Then the price moved too far and trading paused, so the rest was cancelled.')
      setOutcome({ tone: 'good', text: parts.join(' ') })
    } catch (error) {
      setOutcome({
        tone: 'bad',
        text: error instanceof ApiError ? error.message : 'The exchange did not answer. Check your orders before trying again.',
      })
    }
  }

  return (
    <form className="ticket" onSubmit={submit} aria-label="Order ticket" noValidate>
      <Choice
        label="Side" value={side} onChange={setSide} className="sides"
        options={[['BUY', '▲ Buy'], ['SELL', '▼ Sell']]}
      />
      <Choice
        label="Order type" value={type} onChange={setType}
        options={[['MARKET', 'Market'], ['LIMIT', 'Limit']]}
      />
      <label className="field">
        <span>Shares</span>
        <input
          ref={quantityInput} type="text" inputMode="numeric" autoComplete="off" value={quantityText}
          onChange={(event) => setQuantityText(event.target.value)}
        />
      </label>
      {market ? (
        <p className="field"><span>Price</span><output>Best available</output></p>
      ) : (
        <label className="field">
          <span>Limit price</span>
          <input
            type="text" inputMode="decimal" autoComplete="off" value={priceText}
            onChange={(event) => setPriceText(event.target.value)}
            onKeyDown={(event) => {
              const by = { ArrowUp: 1, ArrowDown: -1 }[event.key]
              if (by && price !== null) {
                event.preventDefault()
                setPriceText(formatPlain(Math.max(1, price + by)))
              }
            }}
          />
        </label>
      )}
      <p className="field">
        <span>{side === 'BUY' ? (market ? 'Estimated cost' : 'Cash to reserve') : (market ? 'Estimated proceeds' : 'Value')}</span>
        <output>{formatCash(value)}</output>
      </p>
      <button className={`submit ${side === 'BUY' ? 'buy' : 'sell'}`} disabled={problem !== '' || outcome?.tone === 'busy'}>
        {side === 'BUY' ? 'Buy' : 'Sell'} {quantity ? formatCount(quantity) : ''} {book.symbol}
      </button>
      <p className="outcome" data-tone={problem ? 'bad' : outcome?.tone} role="status">
        {problem || outcome?.text || 'Press B or S to switch sides, Enter to send.'}
      </p>
    </form>
  )
}

function Choice<T extends string>({ label, value, options, onChange, className = '' }: {
  label: string; value: T; options: [T, string][]; onChange: (value: T) => void; className?: string
}) {
  return (
    <fieldset className={`choice ${className}`}>
      <legend className="hidden">{label}</legend>
      {options.map(([option, text]) => (
        <label key={option} data-option={option}>
          <input type="radio" name={label} checked={option === value} onChange={() => onChange(option)} />
          <span>{text}</span>
        </label>
      ))}
    </fieldset>
  )
}

const formatPlain = (ticks: number) => (ticks / 100).toFixed(2)
