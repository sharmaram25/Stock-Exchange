import { backend } from '#backend'
import { useState } from 'react'
import { hasMajority, type Machine } from '../cluster/cluster'
import { useCluster } from '../cluster/system'
import { formatCount } from '../money'

const time = new Intl.DateTimeFormat('en-GB', { hour: '2-digit', minute: '2-digit', second: '2-digit' })
const controls = backend.cluster

/** The machines behind the screen: who leads, who has fallen behind, and buttons to make things go wrong. */
export function Cluster() {
  const { machines, leader, term, events } = useCluster()
  const [comparing, setComparing] = useState(false)
  if (machines.length === 0) return null
  const healthy = hasMajority(machines)
  return (
    <section className="cluster" aria-label="Cluster">
      <div className="cluster-head">
        <h2>{machines.length} machines, one log</h2>
        <p data-healthy={healthy}>
          {!healthy ? 'No majority. Orders wait.' : leader ? `Term ${term}. Any one can fail.` : 'Electing a new leader'}
        </p>
        {controls && (
          <button
            className="quiet"
            disabled={comparing || !leader}
            onClick={() => {
              setComparing(true)
              controls.compare().catch(() => {}).finally(() => setComparing(false))
            }}
          >
            {comparing ? 'Comparing' : 'Compare their states'}
          </button>
        )}
      </div>
      <ul className="machines">
        {machines.map((machine) => <MachineCard key={machine.id} machine={machine} leads={machine.id === leader} />)}
      </ul>
      <div className="events" aria-label="What happened" tabIndex={0} role="log">
        <ol>
          {events.map((event) => (
            <li key={event.id}><time>{time.format(event.at)}</time> {event.text}</li>
          ))}
        </ol>
      </div>
    </section>
  )
}

function MachineCard({ machine, leads }: { machine: Machine; leads: boolean }) {
  const { id, running, cut } = machine
  const state = !running ? 'down' : cut ? 'cut' : leads ? 'leader' : machine.role === 'CANDIDATE' ? 'candidate' : 'follower'
  const [mark, label] = {
    down: ['✕', 'Not running'], cut: ['⊘', 'Cut off'], leader: ['◆', 'Leader'],
    candidate: ['◇', 'Asking for votes'], follower: ['○', 'Follower'],
  }[state]
  return (
    <li data-state={state}>
      <p className="who"><b>Machine {id}</b> <span aria-hidden="true">{mark}</span> {label}</p>
      <p className="progress">{progress(machine, state)}</p>
      {controls && (
        <p className="tamper">
          {running
            ? <button className="quiet" onClick={() => controls.kill(id)} aria-label={`Kill machine ${id}`}>Kill</button>
            : <button className="quiet" onClick={() => controls.start(id)} aria-label={`Start machine ${id}`}>Start</button>}
          {running && (
            <button className="quiet" onClick={() => controls.cut(id, !cut)} aria-label={`${cut ? 'Reconnect' : 'Cut off'} machine ${id}`}>
              {cut ? 'Reconnect' : 'Cut off'}
            </button>
          )}
        </p>
      )}
    </li>
  )
}

function progress({ sequence, behind }: Machine, state: string) {
  if (state === 'down') return 'its log is still on disk'
  if (state === 'leader') return `command ${formatCount(sequence)}`
  if (behind === null) return 'reading its log'
  return behind === 0 ? 'in sync' : `${formatCount(Math.ceil(behind / 1_000))} KB behind`
}
