import { backend } from '#backend'
import { useCallback, useEffect, useState } from 'react'
import { api, ApiError, type Session } from './api'
import { Balances } from './components/Balances'
import { BookPanel } from './components/BookPanel'
import { Chart } from './components/Chart'
import { Cluster } from './components/Cluster'
import { CrashButton, CrashReport } from './components/Crash'
import { TimeMachine } from './components/TimeMachine'
import { Orders } from './components/Orders'
import { Ticket } from './components/Ticket'
import { UnderTheHood } from './components/UnderTheHood'
import { Trades } from './components/Trades'
import { Instruments } from './components/Instruments'
import { feed, useFeed } from './feed/feed'
import { formatCount } from './money'

export interface Draft { price: number; at: number }

export function App() {
  const { market, connected, crash } = useFeed()
  const [session, setSession] = useState<Session | null>(null)
  const [joinProblem, setJoinProblem] = useState('')
  const [selected, setSelected] = useState(0)
  const [picked, setPicked] = useState<Draft | null>(null)

  // Asked again whenever someone else answers, and not before anyone does.
  const processId = market?.processId
  useEffect(() => {
    if (processId) api.session().then((existing) => setSession(existing ?? null), () => {})
  }, [processId])

  const ended = market?.accountClosed ?? false
  useEffect(() => {
    if (ended) setSession(null)
  }, [ended])

  const join = useCallback(async () => {
    setJoinProblem('')
    try {
      const joined = await api.join()
      setSession(joined)
      feed.reconnect()
      return true
    } catch (error) {
      setJoinProblem(error instanceof ApiError ? error.message : 'Could not reach the exchange. Please try again.')
      return false
    }
  }, [])

  const [broken, setBroken] = useState('')
  useEffect(() => {
    const show = (event: Event) => setBroken((event as CustomEvent<string>).detail)
    document.addEventListener('exchange-unavailable', show)
    return () => document.removeEventListener('exchange-unavailable', show)
  }, [])

  if (broken) {
    return (
      <main className="loading">
        <div>
          <h1>The exchange could not start in this browser</h1>
          <p>It keeps its log in the browser's private file storage, which private windows and older browsers may not have.</p>
          <p className="problem">{broken}</p>
        </div>
      </main>
    )
  }
  if (!market) {
    return (
      <main className="loading" aria-busy="true">
        <p>{backend.edition === 'browser' ? 'Starting three machines in your browser' : 'Connecting to the exchange'}</p>
      </main>
    )
  }
  const book = market.books[selected]!
  const account = session ? market.account : null

  return (
    <>
      <header className="top">
        <h1>Replay Exchange</h1>
        <p className="notice">Simulated market. No real money.</p>
        <p className="link-state" data-on={connected}>
          <span aria-hidden="true">{connected ? '●' : '○'}</span>
          {connected ? 'Live' : 'Reconnecting'}
          <span className="sequence" title="Sequence number of the last command. Every one is on disk before you see it.">
            command {formatCount(market.sequence)}
          </span>
        </p>
        <TimeMachine instrument={selected} />
        <CrashButton ensureSession={async () => session !== null || join()} connected={connected} />
      </header>

      <Cluster />
      {crash && <CrashReport crash={crash} onDismiss={() => feed.dismissCrash()} />}

      <main className="desk">
        <div className="left">
          <Instruments
            books={market.books}
            selected={selected}
            onSelect={(index) => {
              setSelected(index)
              setPicked(null)
            }}
          />
          <UnderTheHood />
        </div>
        <Chart key={book.symbol} book={book} processId={market.processId} />
        <BookPanel
          key={`book-${book.symbol}`}
          book={book}
          mine={account?.orders ?? []}
          onPick={(price) => setPicked({ price, at: Date.now() })}
        />
        <section className="side" aria-label="Trade">
          {session ? (
            <>
              <Ticket key={book.symbol} book={book} account={account} picked={picked} />
              <Balances books={market.books} account={account} session={session} />
            </>
          ) : (
            <Join ended={ended} problem={joinProblem} onJoin={join} />
          )}
        </section>
        <Trades book={book} />
        <Orders books={market.books} account={account} signedIn={session !== null} />
      </main>
    </>
  )
}

function Join({ ended, problem, onJoin }: { ended: boolean; problem: string; onJoin: () => Promise<boolean> }) {
  const [busy, setBusy] = useState(false)
  return (
    <div className="join">
      <h2>{ended ? 'Your guest session ended' : 'Trade against the bots'}</h2>
      <p>You get $100,000 in pretend cash and 100 shares of everything. No email, no password.</p>
      <button
        className="primary"
        disabled={busy}
        onClick={async () => {
          setBusy(true)
          if (!(await onJoin())) setBusy(false)
        }}
      >
        Start trading
      </button>
      <p role="alert" className="problem">{problem}</p>
      <p className="aside">
        Then try to break it: place an order, press <b>Crash the exchange</b>, and check that your order survived.
      </p>
    </div>
  )
}
