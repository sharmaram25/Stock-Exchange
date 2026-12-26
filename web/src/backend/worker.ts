import * as exchange from '#engine'
import type { NewOrder } from '../api'
import type { ClusterStatus } from '../cluster/cluster'

/** From the page. A worker is one machine of the cluster. */
export type Request =
  | { kind: 'start'; machine: number; machines: number; files: string }
  | { kind: 'link'; to: number; port: MessagePort }
  | { kind: 'cut'; off: boolean }
  | { kind: 'stand' }
  | { kind: 'connect' }
  | { kind: 'pace'; hidden: boolean }
  | { kind: 'request'; id: number; method: string; path: string; body?: unknown; key?: string }

export type Answer =
  | { kind: 'ready' }
  | { kind: 'failed'; reason: string }
  | { kind: 'status'; status: ClusterStatus }
  | { kind: 'message'; text: string }
  | { kind: 'reply'; id: number; status: number; text: string }

interface AccessHandle {
  read(into: Int8Array, options: { at: number }): number
  write(from: Int8Array, options: { at: number }): number
  truncate(size: number): void
  getSize(): number
  flush(): void
}

/** How long a leader may be silent. Workers of a busy browser can be late, so this is not as short as it could be. */
const ELECTION = 800
const WAKE = 25
const TRADE = 350
const TRADE_HIDDEN = 5_000 // the screen expects a sign of life every 9 seconds
const OPEN_PATIENCE = 15_000

const post = (answer: Answer) => self.postMessage(answer)
const links = new Map<number, MessagePort>()
let started = false
let isCut = false
let doomed = false
let trading = 0
let waking = 0

/** A machine that was just killed may still hold its files for a moment. */
async function open(directory: FileSystemDirectoryHandle, file: string) {
  const entry = await directory.getFileHandle(file, { create: true })
  for (const deadline = Date.now() + OPEN_PATIENCE; ;) {
    try {
      const handle = await (entry as unknown as { createSyncAccessHandle(): Promise<AccessHandle> }).createSyncAccessHandle()
      return {
        size: () => handle.getSize(),
        read(position: number, length: number) {
          const bytes = new Int8Array(length)
          return bytes.subarray(0, handle.read(bytes, { at: position }))
        },
        append(bytes: Int8Array) {
          const written = handle.write(bytes, { at: handle.getSize() })
          if (written !== bytes.length) throw new Error('The browser is out of storage')
        },
        truncate: (size: number) => handle.truncate(size),
        flush: () => handle.flush(),
      }
    } catch (error) {
      if ((error as DOMException).name !== 'NoModificationAllowedError' || Date.now() > deadline) throw error
      await new Promise((resolve) => setTimeout(resolve, 40))
    }
  }
}

async function start(machine: number, machines: number, files: string) {
  const directory = await navigator.storage.getDirectory()
  const [log, votes] = await Promise.all([open(directory, `${files}-${machine}.log`), open(directory, `${files}-${machine}.votes`)])
  exchange.start(log, votes, machine, machines, ELECTION, crypto.randomUUID().slice(0, 8), {
    message: (text) => post({ kind: 'message', text }),
    reply,
    status: (text) => post({ kind: 'status', status: JSON.parse(text) as ClusterStatus }),
    send(to, message) {
      if (!isCut) links.get(to)?.postMessage(message, [message.buffer])
    },
  })
  started = true
  waking = self.setInterval(wake, WAKE)
  post({ kind: 'ready' })
}

function wake() {
  guard(() => {
    if (exchange.wake()) self.setTimeout(wake, 0) // messages get their turn in between
  })
}

function receive(message: Int8Array) {
  if (!started || isCut) return
  guard(() => {
    if (exchange.receive(message)) self.setTimeout(wake, 0)
  })
}

function pace(hidden: boolean) {
  clearInterval(trading)
  trading = self.setInterval(() => guard(exchange.trade), hidden ? TRADE_HIDDEN : TRADE)
}

/** After an error nothing is certain any more, so stop, as the server does. */
function guard(action: () => void) {
  if (doomed) return
  try {
    action()
  } catch (error) {
    stop()
    post({ kind: 'failed', reason: String(error) })
    throw error
  }
}

function stop() {
  doomed = true
  clearInterval(trading)
  clearInterval(waking)
}

function reply(id: number, text: string) {
  const { status, body } = JSON.parse(text) as { status: number; body: unknown }
  post({ kind: 'reply', id, status, text: body === null ? '' : JSON.stringify(body) })
}

function route(id: number, method: string, path: string, body: unknown, key = '') {
  const url = new URL(path, 'http://local')
  const [, , resource, detail = ''] = url.pathname.split('/')
  switch (`${method} ${resource}`) {
    case 'GET session': return reply(id, exchange.session())
    case 'POST session': return exchange.join(id)
    case 'GET orders': return reply(id, exchange.orders())
    case 'POST orders': {
      const { symbol, side, type, price = 0, quantity } = body as NewOrder
      return exchange.place(id, key, symbol, side, type, price, quantity)
    }
    case 'DELETE orders': return exchange.cancel(id, key, Number(detail))
    case 'GET candles': return reply(id, exchange.candles(detail, Number(url.searchParams.get('seconds'))))
    case 'GET system': return reply(id, exchange.system())
    case 'GET moments': return reply(id, exchange.moment(Number(detail), Number(url.searchParams.get('instrument'))))
    case 'POST crash':
      exchange.announceCrash()
      return stop() // nothing may happen after the last words
    default: return reply(id, '{"status":404,"body":{"code":"NOT_FOUND","message":"There is nothing here."}}')
  }
}

self.onmessage = ({ data }: MessageEvent<Request>) => {
  if (doomed) return
  switch (data.kind) {
    case 'start':
      start(data.machine, data.machines, data.files).catch((error: unknown) => post({ kind: 'failed', reason: String(error) }))
      break
    case 'link':
      links.get(data.to)?.close()
      links.set(data.to, data.port)
      data.port.onmessage = (event: MessageEvent<Int8Array>) => receive(event.data)
      break
    case 'cut': isCut = data.off; break
    case 'stand': guard(exchange.stand); break
    case 'connect': guard(exchange.connect); break
    case 'pace': pace(data.hidden); break
    case 'request': guard(() => route(data.id, data.method, data.path, data.body, data.key))
  }
}
