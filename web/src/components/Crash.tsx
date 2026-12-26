import { backend } from '#backend'
import { useEffect, useRef, useState } from 'react'
import { ApiError } from '../api'
import { useCluster } from '../cluster/system'
import { type Crash, verdict } from '../feed/crash'
import { feed } from '../feed/feed'
import { formatCount } from '../money'

export function CrashButton({ ensureSession, connected }: { ensureSession: () => Promise<boolean>; connected: boolean }) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [problem, setProblem] = useState('')
  const [busy, setBusy] = useState(false)
  const inCluster = useCluster().machines.length > 0

  async function crash(all: boolean) {
    setBusy(true)
    setProblem('')
    try {
      if (await ensureSession()) {
        await feed.crash(all)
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
        <h2 id="crash-title">Kill the {inCluster ? 'leader' : 'server process'}?</h2>
        {inCluster ? (
          <p>
            It ends on the spot, with no shutdown and nothing saved first. Every order that was answered is on the
            disks of two machines by then. The other two notice the silence, elect one of them and carry on, and
            your browser checks that its state is exactly the same.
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
          <button className="crash" disabled={busy} onClick={() => crash(false)}>{inCluster ? 'Kill the leader' : 'Kill it'}</button>
          {backend.cluster && <button className="crash" disabled={busy} onClick={() => crash(true)}>Kill all three</button>}
          <button className="quiet" onClick={() => dialog.current?.close()}>Keep trading</button>
        </div>
      </dialog>
    </>
  )
}

const seconds = (millis: number) => `${(millis / 1_000).toFixed(1)} s`

export function CrashReport({ crash, onDismiss }: { crash: Crash; onDismiss: () => void }) {
  const [now, setNow] = useState(Date.now)
  const result = verdict(crash)
  const waiting = result === 'waiting'
  useEffect(() => {
    if (!waiting) return
    const timer = setInterval(() => setNow(Date.now()), 100)
    return () => clearInterval(timer)
  }, [waiting])

  const { next } = crash
  const inCluster = crash.machine > 0
  const tookOver = inCluster && !crash.all && next?.machine !== crash.machine
  const killed = !inCluster ? 'The server process was killed' : crash.all ? 'All three machines were killed'
    : `Machine ${crash.machine}, the leader, was killed`
  return (
    <section className="crash-report" data-result={result} aria-label="Crash report">
      <h2 role="status">
        {waiting && killed}
        {result === 'match' && (tookOver ? `✓ Machine ${next?.machine} took over with nothing lost` : '✓ Recovered with nothing lost')}
        {result === 'mismatch' && '✕ The state after recovery is different'}
      </h2>
      <dl>
        <div><dt>Before the crash</dt><dd>command {formatCount(crash.sequence)}</dd><dd><Hash value={crash.hash} /></dd></div>
        <div>
          <dt>{next && inCluster ? `On machine ${next.machine} now` : 'After recovery'}</dt>
          {crash.now ? (
            <>
              <dd>command {formatCount(crash.now.sequence)}</dd>
              <dd><Hash value={crash.now.hash} /></dd>
            </>
          ) : (
            <dd>
              {next ? `working out its state at command ${formatCount(crash.sequence)}`
                : `waiting for a new ${inCluster ? 'leader' : 'process'}, ${seconds(Math.max(0, now - crash.at))}`}
            </dd>
          )}
        </div>
      </dl>
      {next && !waiting && (
        <p>
          {inCluster
            ? <>
                Machine {next.machine} was elected for term {next.term}. Nobody could trade for {seconds(next.downMillis)}
                {crash.all && ', mostly a pause so that you can see it'}.
                It worked out the state at command {formatCount(crash.sequence)} from its own copy of the log.
              </>
            : <>
                Replayed {formatCount(next.recovery.replayed)} commands{next.recovery.snapshotSequence > 0
                  && ` after the snapshot at ${formatCount(next.recovery.snapshotSequence)}`} in {next.recovery.millis.toFixed(0)} ms.
                Offline for {seconds(next.downMillis)}, mostly restarting Java.
              </>}
          {' '}The hashes cover every balance, order and queue position, and were compared in your browser.
        </p>
      )}
      {!waiting && <button className="quiet" onClick={onDismiss}>Dismiss</button>}
    </section>
  )
}

function Hash({ value }: { value: string }) {
  return <code title={value}>{value.slice(0, 32)}</code>
}
