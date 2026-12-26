import { backend } from '#backend'
import type { ClusterStatus } from './cluster/cluster'
import type { BookMessage, LevelChange, Recovery, Side, Trade } from './feed/messages'

export interface Session { account: number; expiresAt: number; cash: number; shares: number }
export interface NewOrder { symbol: string; side: Side; type: 'LIMIT' | 'MARKET'; price?: number; quantity: number }
export interface Accepted {
  orderId: number; filledQuantity: number; filledValue: number; restingQuantity: number; reason: string
}
export interface PastOrder {
  id: number; symbol: string; side: Side; type: 'LIMIT' | 'MARKET'; price: number; quantity: number
  filled: number; filledValue: number; status: 'OPEN' | 'FILLED' | 'CANCELLED'; reason: string; time: number
}
export interface Candle { time: number; open: number; high: number; low: number; close: number; volume: number }

export interface SystemStatus {
  processId: string; sequence: number; projectedSequence: number; queued: number; viewers: number
  recovery: Recovery; crashAvailableAt: number
  /** Null without a cluster. */
  cluster: ClusterStatus | null
}

/** What a past command asked for and what became of it. */
export interface Step {
  kind: 'LEAD' | 'LIST' | 'REOPEN' | 'OPEN' | 'CLOSE' | 'PLACE' | 'CANCEL'; who: string | null; symbol: string | null
  side: Side | null; type: 'LIMIT' | 'MARKET' | null; price: number; quantity: number; order: number
  accepted: boolean; reason: string; filled: number; resting: number
}
/** The exchange just after one command. */
export interface Moment {
  sequence: number; earliest: number; latest: number; time: number; command: Step | null
  book: BookMessage; changed: LevelChange[]; trades: Trade[]; hash: string
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message)
  }
}

async function request<T>(method: string, path: string, body?: unknown, key?: string): Promise<T> {
  const { status, text } = await backend.request(method, path, body, key)
  if (status < 300) return (text ? JSON.parse(text) : undefined) as T
  let problem = { code: 'UNKNOWN', message: 'The exchange did not understand the request.' }
  try {
    problem = JSON.parse(text)
  } catch {
    // An answer from something in between, such as a proxy.
  }
  throw new ApiError(status, problem.code, problem.message)
}

/** No answer, or an answer that says the outcome is unknown or nothing happened yet. */
const isWorthRetrying = (error: unknown) =>
  error instanceof TypeError || (error instanceof ApiError && [502, 503, 504].includes(error.status))

/**
 * Sends a command until the exchange gives a definite answer. Every attempt carries the same key, so the
 * command runs at most once even if the server died after running it and before answering.
 */
export async function untilAnswered<T>(
  attempt: (key: string) => Promise<T>,
  onRetry: () => void,
  { giveUpAfter = 45_000, pause = 400 } = {},
): Promise<T> {
  const key = crypto.randomUUID?.() ?? randomUuid()
  const deadline = Date.now() + giveUpAfter
  while (true) {
    try {
      return await attempt(key)
    } catch (error) {
      if (!isWorthRetrying(error) || Date.now() > deadline) throw error
      onRetry()
      await new Promise((resolve) => setTimeout(resolve, pause))
    }
  }
}

/** crypto.randomUUID only exists on HTTPS and localhost. */
function randomUuid(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = [...bytes].map((byte) => byte.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

export const api = {
  session: () => request<Session | undefined>('GET', '/api/session'),
  join: () => request<Session>('POST', '/api/session'),
  place: (order: NewOrder, onRetry: () => void) =>
    untilAnswered((key) => request<Accepted>('POST', '/api/orders', order, key), onRetry),
  cancel: (id: number, onRetry: () => void) =>
    untilAnswered((key) => request<Accepted>('DELETE', `/api/orders/${id}`, undefined, key), onRetry),
  pastOrders: () => request<PastOrder[]>('GET', '/api/orders'),
  candles: (symbol: string, seconds: number) =>
    request<Candle[]>('GET', `/api/candles/${symbol}?seconds=${seconds}`),
  /** Only the browser edition can kill all machines at once. */
  crash: (all: boolean) => request<void>('POST', '/api/crash', all ? { all } : undefined),
  moment: (sequence: number, instrument: number) =>
    request<Moment>('GET', `/api/moments/${sequence}?instrument=${instrument}`),
  system: () => request<SystemStatus>('GET', '/api/system'),
}
