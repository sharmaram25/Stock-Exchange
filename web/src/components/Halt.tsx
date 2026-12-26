import { useEffect, useState } from 'react'
import type { Halt as HaltMessage } from '../feed/messages'
import { formatCount, formatPrice } from '../money'

/** Shown while trading is paused: how long for, and where it would reopen right now. */
export function Halt({ halt }: { halt: HaltMessage }) {
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 250)
    return () => clearInterval(timer)
  }, [])
  const seconds = Math.max(0, Math.ceil((halt.ends - now) / 1_000))
  return (
    <div className="halt">
      <p role="status"><b>Trading paused.</b> The price moved too far, too fast.</p>
      <p>
        {seconds > 0 ? `Reopens in ${seconds} s` : 'Reopening'}
        {halt.quantity > 0
          ? ` at about ${formatPrice(halt.price)}, trading ${formatCount(halt.quantity)} shares at that one price.`
          : '. Limit orders placed now take part in the reopening auction.'}
      </p>
    </div>
  )
}
