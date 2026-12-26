import * as exchange from '#engine'
import type { NewOrder } from '../api'

export type Request =
  | { kind: 'start'; file: string | null }
  | { kind: 'connect' }
  | { kind: 'pace'; hidden: boolean }
  | { kind: 'request'; id: number; method: string; path: string; body?: unknown; key?: string }

export type Answer =
  | { kind: 'ready'; file: string }
  | { kind: 'failed'; reason: string }
  | { kind: 'message'; text: string }
  | { kind: 'reply'; id: number; status: number; text: string }

interface AccessHandle {
  read(into: Int8Array, options: { at: number }): number
  write(from: Int8Array, options: { at: number }): number
  truncate(size: number): void
  getSize(): number
  flush(): void
}

/** Named after the log format, so that a browser with an older log starts a new one. */
const MAIN_FILE = 'log-v2.bin'
const LARGEST_LOG = 64 * 1024 * 1024
const TICK = 350
const TICK_HIDDEN = 5_000 // the screen expects a sign of life every 9 seconds
const DAY = 24 * 60 * 60 * 1_000

const post = (answer: Answer) => self.postMessage(answer)
let timer = 0
let doomed = false

/** Only one worker can hold a log. A second tab gets a market of its own instead of an error. */
async function openLog(preferred: string | null): Promise<{ file: string; handle: AccessHandle }> {
  const directory = await navigator.storage.getDirectory()
  await removeOldLogs(directory)
  const attempt = async (file: string) => {
    const entry = await directory.getFileHandle(file, { create: true })
    return (entry as unknown as { createSyncAccessHandle(): Promise<AccessHandle> }).createSyncAccessHandle()
  }
  const deadline = Date.now() + (preferred ? 15_000 : 1_500)
  const file = preferred ?? MAIN_FILE
  while (true) {
    try {
      return { file, handle: await attempt(file) }
    } catch (error) {
      if ((error as DOMException).name !== 'NoModificationAllowedError') throw error
      if (Date.now() > deadline) {
        const own = `log-v2-${crypto.randomUUID()}.bin`
        return { file: own, handle: await attempt(own) }
      }
      await new Promise((resolve) => setTimeout(resolve, 40)) // a killed worker may still hold it for a moment
    }
  }
}

/** Logs in an older format, and those of second tabs that were closed long ago. */
async function removeOldLogs(directory: FileSystemDirectoryHandle) {
  for await (const [name, entry] of (directory as unknown as { entries(): AsyncIterable<[string, FileSystemFileHandle]> }).entries()) {
    if (name === MAIN_FILE) continue
    try {
      if (!name.startsWith('log-v2') || Date.now() - (await entry.getFile()).lastModified > DAY) await directory.removeEntry(name)
    } catch {
      // In use.
    }
  }
}

async function start(preferred: string | null) {
  const { file, handle } = await openLog(preferred)
  if (handle.getSize() > LARGEST_LOG) handle.truncate(0)
  exchange.start(
    {
      size: () => handle.getSize(),
      read(position, length) {
        const bytes = new Int8Array(length)
        return bytes.subarray(0, handle.read(bytes, { at: position }))
      },
      append(bytes) {
        const written = handle.write(bytes, { at: handle.getSize() })
        if (written !== bytes.length) throw new Error('The browser is out of storage')
      },
      truncate: (size) => handle.truncate(size),
      flush: () => handle.flush(),
    },
    crypto.randomUUID().slice(0, 8),
    (text) => post({ kind: 'message', text }),
  )
  post({ kind: 'ready', file })
}

function pace(hidden: boolean) {
  clearInterval(timer)
  timer = self.setInterval(() => guard(exchange.tick), hidden ? TICK_HIDDEN : TICK)
}

/** After an error nothing is certain any more, so stop, as the server does. */
function guard(action: () => void) {
  try {
    action()
  } catch (error) {
    clearInterval(timer)
    post({ kind: 'failed', reason: String(error) })
    throw error
  }
}

function route(method: string, path: string, body: unknown, key = ''): string {
  const url = new URL(path, 'http://local')
  const [, , resource, detail = ''] = url.pathname.split('/')
  switch (`${method} ${resource}`) {
    case 'GET session': return exchange.session()
    case 'POST session': return exchange.join()
    case 'GET orders': return exchange.orders()
    case 'POST orders': {
      const { symbol, side, type, price = 0, quantity } = body as NewOrder
      return exchange.place(key, symbol, side, type, price, quantity)
    }
    case 'DELETE orders': return exchange.cancel(key, Number(detail))
    case 'GET candles': return exchange.candles(detail, Number(url.searchParams.get('seconds')))
    case 'GET system': return exchange.system()
    case 'GET moments': return exchange.moment(Number(detail), Number(url.searchParams.get('instrument')))
    case 'POST crash':
      // Nothing may happen after the hash is taken, or the comparison would be unfair.
      doomed = true
      clearInterval(timer)
      exchange.announceCrash()
      return '{"status":202,"body":null}'
    default: return '{"status":404,"body":{"code":"NOT_FOUND","message":"There is nothing here."}}'
  }
}

self.onmessage = ({ data }: MessageEvent<Request>) => {
  if (doomed) return
  if (data.kind === 'start') {
    start(data.file).catch((error: unknown) => post({ kind: 'failed', reason: String(error) }))
  } else if (data.kind === 'connect') {
    guard(exchange.connect)
  } else if (data.kind === 'pace') {
    pace(data.hidden)
  } else {
    guard(() => {
      const { status, body } = JSON.parse(route(data.method, data.path, data.body, data.key)) as { status: number; body: unknown }
      post({ kind: 'reply', id: data.id, status, text: body === null ? '' : JSON.stringify(body) })
    })
  }
}
