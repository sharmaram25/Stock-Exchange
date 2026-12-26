import { backend } from '#backend'
import { useEffect, useRef, useState } from 'react'
import { api, ApiError } from '../api'
import { type Crash, verdict } from '../feed/crash'
import { formatCount } from '../money'

const inBrowser = backend.edition === 'browser'

export function CrashButton({ ensureSession, connected }: { ensureSession: () => Promise<boolean>; connected: boolean }) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [problem, setProblem] = useState('')
  const [busy, setBusy] = useState(false)

  async function crash() {
    setBusy(true)
    setProblem('')
    try {
      if (await ensureSession()) {
        await api.crash()
        dialog.current?.close()
      } else {
        setProblem('Could not start a guest session, which is needed to crash the exchange.')
      }
    } catch (error) {
      setProblem(error instanceof ApiError ? error.message : 'The exchange did not answer.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <button
        className="crash"
        disabled={!connected}
        onClick={() => {
          setProblem('')
          dialog.current?.showModal()
        }}
      >
        Crash the exchange
      </button>
      <dialog ref={dialog} aria-labelledby="crash-title">
        <h2 id="crash-title">Kill the {inBrowser ? 'engine' : 'server process'}?</h2>
        {inBrowser ? (
          <p>
            This ends the engine's thread on the spot, with no shutdown and nothing saved first. Orders that were
            answered are already in the log. A new engine starts, replays that log, and this page checks that the
            state is exactly the same.
          </p>
        ) : (
          <p>
            This halts the Java process for everyone, with no shutdown and nothing saved first. Orders that were
            answered are already on disk. The server restarts, replays its log, and your browser checks that the
            state is exactly the same.
          </p>
        )}
        <p role="alert" className="problem">{problem}</p>
        <div className="actions">
          <button className="crash" disabled={busy} onClick={crash}>Kill it</button>
          <button className="quiet" onClick={() => dialog.current?.close()}>Keep trading</button>
        </div>
      </dialog>
    </>
  )
}

export function CrashReport({ crash, onDismiss }: { crash: Crash; onDismiss: () => void }) {
  const [now, setNow] = useState(Date.now)
  const waiting = crash.recovered === null
  useEffect(() => {
    if (!waiting) return
    const timer = setInterval(() => setNow(Date.now()), 100)
    return () => clearInterval(timer)
  }, [waiting])

  const result = verdict(crash)
  const recovery = crash.recovered?.recovery
  const seconds = (millis: number) => `${(millis / 1_000).toFixed(1)} s`

  return (
    <section className="crash-report" data-result={result} aria-label="Crash report">
      <h2 role="status">
        {result === 'waiting' && `The ${inBrowser ? 'engine' : 'server process'} was killed`}
        {result === 'match' && '✓ Recovered with nothing lost'}
        {result === 'mismatch' && '✕ The state after recovery is different'}
      </h2>
      <dl>
        <div><dt>Before the crash</dt><dd>command {formatCount(crash.sequence)}</dd><dd><Hash value={crash.hash} /></dd></div>
        <div>
          <dt>After recovery</dt>
          {recovery ? (
            <>
              <dd>command {formatCount(recovery.lastSequence)}</dd>
              <dd><Hash value={recovery.hash} /></dd>
            </>
          ) : <dd>waiting for a new {inBrowser ? 'engine' : 'process'}, {seconds(Math.max(0, now - crash.at))}</dd>}
        </div>
      </dl>
      {crash.recovered && recovery && (
        <p>
          Replayed {formatCount(recovery.replayed)} commands{recovery.snapshotSequence > 0
            && ` after the snapshot at ${formatCount(recovery.snapshotSequence)}`} in {recovery.millis.toFixed(0)} ms.
          Offline for {seconds(crash.recovered.downMillis)}, {inBrowser ? 'mostly a pause so that you can see it' : 'mostly restarting Java'}.
          The hashes cover every balance, order and queue position, and were compared in your browser.
        </p>
      )}
      {!waiting && <button className="quiet" onClick={onDismiss}>Dismiss</button>}
    </section>
  )
}

function Hash({ value }: { value: string }) {
  return <code title={value}>{value.slice(0, 32)}</code>
}
