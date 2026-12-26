import { backend } from '#backend'
import { useEffect, useState } from 'react'
import { api, type SystemStatus } from '../api'
import { formatCount } from '../money'

/** What the server is doing behind the screen, for people who came for the engineering. */
export function UnderTheHood({ processId }: { processId: string }) {
  const [status, setStatus] = useState<SystemStatus | null>(null)
  useEffect(() => {
    let current = true
    const load = () => api.system().then((loaded) => current && setStatus(loaded), () => {})
    void load()
    const timer = setInterval(load, 3_000)
    return () => {
      current = false
      clearInterval(timer)
    }
  }, [processId])
  if (!status) return null
  const behind = status.projectedSequence < 0
    ? 'connecting'
    : formatCount(Math.max(0, status.sequence - status.projectedSequence))
  return (
    <section className="hood" aria-label="Under the hood">
      <h2>Under the hood</h2>
      {backend.edition === 'browser' && (
        <p>The Java engine runs in this browser, compiled to JavaScript. Its log is a file only you have.</p>
      )}
      <dl>
        <div><dt>Commands logged</dt><dd>{formatCount(status.sequence)}</dd></div>
        <div><dt>Waiting in queue</dt><dd>{formatCount(status.queued)}</dd></div>
        <div><dt>History behind by</dt><dd>{behind}</dd></div>
        <div><dt>Replayed at start</dt><dd>{formatCount(status.recovery.replayed)}</dd></div>
        <div><dt>Recovery took</dt><dd>{status.recovery.millis.toFixed(0)} ms</dd></div>
        <div><dt>Process</dt><dd>{status.processId}</dd></div>
      </dl>
      <a href="https://github.com/sharmaram25/Stock-Exchange" target="_blank" rel="noreferrer">Read the code</a>
    </section>
  )
}
