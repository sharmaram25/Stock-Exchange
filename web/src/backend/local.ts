import type { Backend, Socket } from './backend'
import type { Answer, Request } from './worker'

const FILE_KEY = 'log-file-v2'
/** Long enough to see that the exchange is gone; starting again takes far less. */
const RESTART_PAUSE = 900

interface Waiting { resolve: (reply: { status: number; text: string }) => void; reject: (reason: Error) => void }

/** Runs the exchange in a worker, and is the only thing that can kill it. */
class LocalExchange {
  private worker: Worker | null = null
  private ready = false
  private readonly waiting = new Map<number, Waiting>()
  private lastId = 0
  private socket: LocalSocket | null = null

  constructor() {
    document.addEventListener('visibilitychange', () => this.pace())
    this.start()
  }

  request(method: string, path: string, body?: unknown, key?: string) {
    return new Promise<{ status: number; text: string }>((resolve, reject) => {
      if (!this.ready) return reject(new TypeError('The exchange is not running'))
      const id = ++this.lastId
      if (path === '/api/crash') resolve({ status: 202, text: '' }) // the engine will not live to answer
      else this.waiting.set(id, { resolve, reject })
      this.post({ kind: 'request', id, method, path, body, key })
    })
  }

  open(): Socket {
    this.socket = new LocalSocket(() => this.ready && this.post({ kind: 'connect' }))
    if (this.ready) this.post({ kind: 'connect' })
    return this.socket
  }

  private start() {
    const worker = new Worker(new URL('./worker.ts', import.meta.url), { type: 'module' })
    this.worker = worker
    worker.onmessage = ({ data }: MessageEvent<Answer>) => this.worker === worker && this.receive(data)
    worker.onerror = (event) => this.fail(event.message)
    this.post({ kind: 'start', file: sessionStorage.getItem(FILE_KEY) })
  }

  private receive(answer: Answer) {
    if (answer.kind === 'ready') {
      sessionStorage.setItem(FILE_KEY, answer.file)
      this.ready = true
      this.pace()
      if (this.socket) this.post({ kind: 'connect' })
    } else if (answer.kind === 'reply') {
      this.waiting.get(answer.id)?.resolve({ status: answer.status, text: answer.text })
      this.waiting.delete(answer.id)
    } else if (answer.kind === 'message') {
      this.socket?.onmessage?.({ data: answer.text })
      if (answer.text.startsWith('{"type":"crashing"')) this.kill()
    } else {
      this.fail(answer.reason)
    }
  }

  /** Ends the thread wherever it is. It cannot save, clean up or even notice. */
  private kill() {
    this.worker?.terminate()
    this.worker = null
    this.ready = false
    for (const { reject } of this.waiting.values()) reject(new TypeError('The exchange was killed'))
    this.waiting.clear()
    const socket = this.socket
    this.socket = null
    socket?.onclose?.()
    window.setTimeout(() => this.start(), RESTART_PAUSE)
  }

  private fail(reason: string) {
    document.dispatchEvent(new CustomEvent('exchange-unavailable', { detail: reason }))
  }

  private pace() {
    if (this.ready) this.post({ kind: 'pace', hidden: document.hidden })
  }

  private post(message: Request) {
    this.worker?.postMessage(message)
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

const exchange = new LocalExchange()

export const backend: Backend = {
  edition: 'browser',
  request: (method, path, body, key) => exchange.request(method, path, body, key),
  open: () => exchange.open(),
}
