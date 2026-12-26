import { useCallback, useEffect, useRef, useState } from 'react'
import { api, ApiError, type Moment } from '../api'
import type { Level, Side } from '../feed/messages'
import { formatCount, formatPrice, formatTime } from '../money'
import { describe, outcome } from './moment'

const ROWS = 10
const PLAY_EVERY = 220

/** Rewinds the exchange to any recent command and steps through it, by replaying the log. */
export function TimeMachine({ instrument }: { instrument: number }) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [open, setOpen] = useState(false)
  return (
    <>
      <button
        className="quiet rewind"
        onClick={() => {
          setOpen(true)
          dialog.current?.showModal()
        }}
      >
        Time machine
      </button>
      <dialog ref={dialog} className="time-machine" aria-labelledby="time-title" onClose={() => setOpen(false)}>
        {open && <Player instrument={instrument} onClose={() => dialog.current?.close()} />}
      </dialog>
    </>
  )
}

function Player({ instrument, onClose }: { instrument: number; onClose: () => void }) {
  const [moment, setMoment] = useState<Moment | null>(null)
  const [problem, setProblem] = useState('')
  const [playing, setPlaying] = useState(false)
  const wanted = useRef<number | null>(null)
  const busy = useRef(false)

  /** Loads one moment at a time. While dragging, only the newest wish is worth fetching. */
  const go = useCallback(async (sequence: number) => {
    wanted.current = sequence
    if (busy.current) return
    busy.current = true
    try {
      while (wanted.current !== null) {
        const next: number = wanted.current
        wanted.current = null
        setMoment(await api.moment(next, instrument))
        setProblem('')
      }
    } catch (error) {
      setPlaying(false)
      setProblem(error instanceof ApiError ? error.message : 'The exchange did not answer.')
    } finally {
      busy.current = false
    }
  }, [instrument])

  useEffect(() => {
    void go(Number.MAX_SAFE_INTEGER)
  }, [go])

  const at = moment?.sequence ?? 0
  const latest = moment?.latest ?? 0
  useEffect(() => {
    // At the newest command this keeps asking, so playing carries on into the present.
    if (!playing || !moment) return
    const timer = setTimeout(() => void go(moment.sequence + 1), PLAY_EVERY)
    return () => clearTimeout(timer)
  }, [playing, moment, go])

  const step = (by: number) => {
    setPlaying(false)
    void go(at + by)
  }

  return (
    <>
      <div className="title">
        <h2 id="time-title">Time machine</h2>
        <button className="quiet" onClick={onClose}>Back to now</button>
      </div>
      <p className="aside">
        Every command is in the log, and replaying them always gives the same result, so any past moment can be
        rebuilt exactly.
      </p>
      <p role="alert" className="problem">{problem}</p>
      {moment && (
        <>
          <input
            type="range"
            aria-label="Command"
            aria-valuetext={`Command ${formatCount(at)}`}
            min={moment.earliest}
            max={latest}
            value={at}
            onChange={(event) => {
              setPlaying(false)
              const sequence = Number(event.target.value)
              setMoment({ ...moment, sequence }) // the slider follows the hand; the rest follows the answer
              void go(sequence)
            }}
          />
          <div className="transport">
            <button className="quiet" disabled={at <= moment.earliest} onClick={() => step(-1)}>◂ Back one</button>
            <button className="quiet" aria-pressed={playing} onClick={() => setPlaying(!playing)}>
              {playing ? 'Pause' : 'Play'}
            </button>
            <button className="quiet" onClick={() => step(1)}>Forward one ▸</button>
            <span className="position">Command <b>{formatCount(at)}</b> of {formatCount(latest)}, {formatTime(moment.time)}</span>
          </div>
          <div className="moment" aria-live={playing ? 'off' : 'polite'}>
            <p className="what">{describe(moment.command)}</p>
            <p className="aside">{outcome(moment)}</p>
          </div>
          <div className="past-book">
            <Ladder moment={moment} side="BUY" />
            <Ladder moment={moment} side="SELL" />
          </div>
          <p className="aside">State hash <code title={moment.hash}>{moment.hash.slice(0, 32)}</code></p>
        </>
      )}
    </>
  )
}

function Ladder({ moment, side }: { moment: Moment; side: Side }) {
  const levels = (side === 'BUY' ? moment.book.bids : moment.book.asks).slice(0, ROWS)
  const touched = new Set(moment.changed.filter((change) => change.side === side).map((change) => change.price))
  const rows: (Level | null)[] = [...levels, ...Array<null>(ROWS - levels.length).fill(null)]
  return (
    <table>
      <caption>{moment.book.symbol} {side === 'BUY' ? 'buyers' : 'sellers'}</caption>
      <thead><tr><th scope="col">Price</th><th scope="col">Shares</th><th scope="col">Orders</th></tr></thead>
      <tbody>
        {rows.map((level, i) => (
          <tr key={i} data-touched={level !== null && touched.has(level.price)}>
            {level ? (
              <>
                <td>
                  {touched.has(level.price) && <span className="mark" title="Changed by this command">◆</span>}
                  {formatPrice(level.price)}
                </td>
                <td>{formatCount(level.quantity)}</td>
                <td>{level.orders}</td>
              </>
            ) : <td colSpan={3}>&nbsp;</td>}
          </tr>
        ))}
      </tbody>
    </table>
  )
}
