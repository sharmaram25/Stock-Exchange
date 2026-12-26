import { backend } from '#backend'
import { useSystem } from '../cluster/system'
import { formatCount } from '../money'

/** What the exchange is doing behind the screen, for people who came for the engineering. */
export function UnderTheHood() {
  const status = useSystem()
  if (!status) return null
  const behind = status.projectedSequence < 0
    ? 'connecting'
    : formatCount(Math.max(0, status.sequence - status.projectedSequence))
  return (
    <section className="hood" aria-label="Under the hood">
      <h2>Under the hood</h2>
      {backend.edition === 'browser' && (
        <p>Three Java engines, compiled to JavaScript, each with a thread and a log of its own.</p>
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
