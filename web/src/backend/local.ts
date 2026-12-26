import { type ClusterState, type ClusterStatus, EMPTY, type Machine, observe, withEvent } from '../cluster/cluster'
import type { Backend, ClusterControls, Socket } from './backend'
import { chooseFiles } from './files'
import type { Answer, Request } from './worker'

const MACHINES = [1, 2, 3]
/** Long enough to see that the exchange is gone; starting again takes far less. */
const RESTART_ALL_PAUSE = 900
/** The others should have carried on by then. */
const RESTART_ONE_PAUSE = 4_000
const TELL_AT_MOST_EVERY = 100
/** A follower lacks something for a few milliseconds after every trade, which is not worth showing. */
const SYNC_GRACE = 1_500

interface Waiting {
  machine: number
  resolve: (reply: { status: number; text: string }) => void
  reject: (reason: Error) => void
}

interface Running { worker: Worker; ready: boolean; status: ClusterStatus | null; cut: boolean; syncedAt: number }

/**
 * Runs three machines, each a worker with a log of its own, and stands in for the network and the load
 * balancer around them. The machines talk to each other directly. This only decides which worker to ask,
 * and is the only thing that can kill one.
 */
class LocalCluster implements ClusterControls {
  private readonly running = new Map<number, Running>()
  private readonly waiting = new Map<number, Waiting>()
  private readonly listeners = new Set<() => void>()
  private state: ClusterState = EMPTY
  private files = ''
  private lastId = 0
  private socket: LocalSocket | null = null
  /** The machine this page is connected to. */
  private leader = 0
  private hadLeader = false
  private historian = 0
  private crashAll = false
  private telling = 0

  constructor() {
    document.addEventListener('visibilitychange', () => this.running.forEach((_, id) => this.pace(id)))
    chooseFiles(MACHINES).then(
      (files) => {
        this.files = files
        MACHINES.forEach((id) => this.launch(id))
        this.look()
      },
      (error: unknown) => this.fail(String(error)),
    )
  }

  // ---------------------------------------------------------------- what the screen uses

  request(method: string, path: string, body?: unknown, key?: string) {
    return new Promise<{ status: number; text: string }>((resolve, reject) => {
      // Working out the past takes a while, and the leader has better things to do.
      const past = /^\/api\/moments\/(\d+)/.exec(path)
      const machine = (past && this.historianFor(Number(past[1]))) || this.leader
      if (!machine) return reject(new TypeError('The exchange is not running'))
      if (path === '/api/crash') {
        this.crashAll = (body as { all?: boolean } | undefined)?.all ?? false
        resolve({ status: 202, text: '' }) // the machine will not live to answer
      }
      this.ask(machine, method, path, body, key, { machine, resolve, reject })
    })
  }

  open(): Socket {
    this.socket = new LocalSocket(() => this.leader && this.post(this.leader, { kind: 'connect' }))
    if (this.leader) this.post(this.leader, { kind: 'connect' })
    return this.socket
  }

  subscribe = (listener: () => void) => {
    this.listeners.add(listener)
    return () => this.listeners.delete(listener)
  }

  getState = () => this.state

  /** Ends the thread wherever it is. It cannot save, clean up or even notice. */
  kill = (id: number) => {
    const machine = this.running.get(id)
    if (!machine) return
    machine.worker.terminate()
    this.running.delete(id)
    this.rejectWaiting(id)
    this.look()
  }

  start = (id: number) => {
    if (this.running.has(id)) return
    this.launch(id)
    this.look()
  }

  cut = (id: number, off: boolean) => {
    const machine = this.running.get(id)
    if (!machine) return
    machine.cut = off
    this.post(id, { kind: 'cut', off })
    this.look()
  }

  compare = async () => {
    const ids = [...this.running].filter(([, { ready, cut }]) => ready && !cut).map(([id]) => id).sort()
    const sequence = Math.min(...ids.map((id) => this.running.get(id)?.status?.sequence ?? 0))
    const answers = await Promise.all(ids.map((id) => new Promise<{ status: number; text: string }>((resolve, reject) =>
      this.ask(id, 'GET', `/api/moments/${sequence}?instrument=0`, undefined, undefined, { machine: id, resolve, reject }))))
    const hashes = new Map(ids.map((id, i) => [id, (JSON.parse(answers[i]!.text) as { hash: string }).hash]))
    const same = new Set(hashes.values()).size === 1
    this.state = withEvent(this.state, same
      ? `Machines ${ids.join(', ')} each worked out the state at command ${sequence.toLocaleString('en-US')} from their own log. All got ${[...hashes.values()][0]!.slice(0, 16)}.`
      : `The machines disagree about command ${sequence}: ${[...hashes].map(([id, hash]) => `${id} says ${hash.slice(0, 16)}`).join(', ')}.`, Date.now())
    this.tell()
    return { sequence, hashes }
  }

  // ---------------------------------------------------------------- machines

  private launch(id: number) {
    const worker = new Worker(new URL('./worker.ts', import.meta.url), { type: 'module' })
    this.running.set(id, { worker, ready: false, status: null, cut: false, syncedAt: 0 })
    const isCurrent = () => this.running.get(id)?.worker === worker
    worker.onmessage = ({ data }: MessageEvent<Answer>) => isCurrent() && this.receive(id, data)
    worker.onerror = (event) => isCurrent() && this.broke(id, event.message)
    this.post(id, { kind: 'start', machine: id, machines: MACHINES.length, files: this.files })
  }

  private receive(id: number, answer: Answer) {
    const machine = this.running.get(id)!
    if (answer.kind === 'ready') {
      machine.ready = true
      for (const [other, { ready }] of this.running) {
        if (other !== id && ready) this.link(id, other)
      }
      this.pace(id)
      this.maybeElect()
    } else if (answer.kind === 'status') {
      machine.status = answer.status
      this.look()
    } else if (answer.kind === 'reply') {
      this.waiting.get(answer.id)?.resolve({ status: answer.status, text: answer.text })
      this.waiting.delete(answer.id)
    } else if (answer.kind === 'message') {
      if (id === this.leader) this.socket?.onmessage?.({ data: answer.text })
      if (answer.text.startsWith('{"type":"crashing"')) this.crash(id)
    } else {
      this.broke(id, answer.reason)
    }
  }

  private link(a: number, b: number) {
    const { port1, port2 } = new MessageChannel()
    this.running.get(a)!.worker.postMessage({ kind: 'link', to: b, port: port1 } satisfies Request, [port1])
    this.running.get(b)!.worker.postMessage({ kind: 'link', to: a, port: port2 } satisfies Request, [port2])
  }

  /** When all have just started nobody is missing a leader yet, and there is no reason to wait until they do. */
  private maybeElect() {
    const all = [...this.running]
    if (all.length < MACHINES.length || all.some(([, { ready }]) => !ready) || all.some(([, { status }]) => status?.leader)) return
    const [longest] = all.sort(([, a], [, b]) => (b.status?.logBytes ?? 0) - (a.status?.logBytes ?? 0))[0]!
    this.post(longest, { kind: 'stand' })
  }

  private crash(id: number) {
    if (this.crashAll) {
      MACHINES.forEach(this.kill)
      window.setTimeout(() => MACHINES.forEach(this.start), RESTART_ALL_PAUSE)
    } else {
      this.kill(id)
      window.setTimeout(() => this.start(id), RESTART_ONE_PAUSE)
    }
  }

  private broke(id: number, reason: string) {
    if (!this.hadLeader) return this.fail(reason)
    console.error(`Machine ${id} stopped`, reason)
    this.kill(id)
  }

  private fail(reason: string) {
    document.dispatchEvent(new CustomEvent('exchange-unavailable', { detail: reason }))
  }

  // ---------------------------------------------------------------- the load balancer

  /** Finds out who leads, and connects the screen to whoever that is now. */
  private look() {
    let leader = 0
    let term = 0
    for (const [id, { status }] of this.running) {
      // Two may believe it for a moment. The one elected later is right.
      if (status?.leads && status.term > term) {
        leader = id
        term = status.term
      }
    }
    if (leader !== this.leader) {
      const before = this.leader
      this.leader = leader
      if (leader) this.hadLeader = true
      const socket = this.socket
      if (before) {
        this.socket = null
        socket?.onclose?.() // the feed opens a new one
      } else if (socket) {
        this.post(leader, { kind: 'connect' }) // it was waiting for this
      }
    }

    const now = Date.now()
    const longest = this.running.get(leader)?.status?.logBytes
    const machines = MACHINES.map((id): Machine => {
      const machine = this.running.get(id)
      const status = machine?.status
      if (!machine || !status) return { id, running: machine !== undefined, cut: false, role: 'FOLLOWER', sequence: 0, behind: null }
      const behind = longest === undefined ? null : Math.max(0, longest - status.logBytes)
      if (behind === 0) machine.syncedAt = now
      return {
        id, running: true, cut: machine.cut,
        role: status.leads || status.role !== 'LEADER' ? status.role : 'FOLLOWER', // elected, but not ready yet
        sequence: status.sequence,
        behind: behind !== null && now - machine.syncedAt < SYNC_GRACE ? 0 : behind,
      }
    })
    this.state = observe(this.state, machines, this.isReachable(leader) ? leader : 0, term, now)
    this.tell()
  }

  private isReachable(leader: number) {
    return leader !== 0 && !this.running.get(leader)!.cut
  }

  private tell() {
    this.telling ||= window.setTimeout(() => {
      this.telling = 0
      this.listeners.forEach((listener) => listener())
    }, TELL_AT_MOST_EVERY)
  }

  /** A machine that does not lead and has applied this command, the same one as last time if possible. */
  private historianFor(sequence: number) {
    const canTell = (id: number) => {
      const { cut, status } = this.running.get(id) ?? { cut: true, status: null }
      return id !== this.leader && !cut && status !== null && status.sequence >= sequence
    }
    if (!canTell(this.historian)) this.historian = MACHINES.find(canTell) ?? 0
    return this.historian
  }

  private ask(id: number, method: string, path: string, body: unknown, key: string | undefined, waiting: Waiting) {
    const request = ++this.lastId
    this.waiting.set(request, waiting)
    this.post(id, { kind: 'request', id: request, method, path, body, key })
  }

  private rejectWaiting(machine: number) {
    for (const [id, entry] of this.waiting) {
      if (entry.machine === machine) {
        entry.reject(new TypeError('The machine was killed'))
        this.waiting.delete(id)
      }
    }
  }

  private pace(id: number) {
    this.post(id, { kind: 'pace', hidden: document.hidden })
  }

  private post(id: number, message: Request) {
    this.running.get(id)?.worker.postMessage(message)
  }
}

class LocalSocket implements Socket {
  onmessage: Socket['onmessage'] = null
  onclose: Socket['onclose'] = null

  constructor(private readonly resync: () => void) {}

  send() {
    this.resync() // the only thing the screen ever sends
  }

  close() {
    this.onmessage = null
    this.onclose = null
  }
}

const cluster = new LocalCluster()

export const backend: Backend = {
  edition: 'browser',
  request: (method, path, body, key) => cluster.request(method, path, body, key),
  open: () => cluster.open(),
  cluster,
}
