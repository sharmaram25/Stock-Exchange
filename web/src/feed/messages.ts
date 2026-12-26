export type Side = 'BUY' | 'SELL'

export interface Level { price: number; quantity: number; orders: number }
export interface Trade {
  id: number; instrument: number; price: number; quantity: number; takerSide: Side; time: number
}
export interface Recovery {
  snapshotSequence: number; lastSequence: number; replayed: number; truncatedBytes: number
  logBytes: number; millis: number; hash: string
}
export interface Holding { available: number; reserved: number }
export interface OpenOrder {
  id: number; instrument: number; side: Side; price: number; quantity: number; remaining: number
}
export interface Fill {
  tradeId: number; order: number; instrument: number; side: Side; price: number; quantity: number; time: number
}

export interface BookMessage {
  instrument: number; symbol: string; name: string; lastPrice: number; openingPrice: number
  bids: Level[]; asks: Level[]
  /** Null while trading normally. */
  halt: Halt | null
}
/** A pause in trading: when it may reopen (0: it just did), and what would trade at which price so far. */
export interface Halt { instrument: number; ends: number; price: number; quantity: number }
export interface SnapshotMessage {
  type: 'snapshot'; sequence: number; processId: string; recovery: Recovery
  /** The leader of the cluster and the number of its term, or 0 when there is no cluster. */
  machine: number; term: number
  books: BookMessage[]; trades: Trade[]
}
export interface LevelChange extends Level { instrument: number; side: Side }
/** Follows on from `previous`; anything else means a message was missed. */
export interface UpdateMessage {
  type: 'update'; previous: number; sequence: number
  levels: LevelChange[]; trades: Trade[]; halts: Halt[]
}
export interface HeartbeatMessage { type: 'heartbeat'; sequence: number }
export interface AccountMessage {
  type: 'account'; account: number; sequence: number; cash: number; reservedCash: number
  holdings: Holding[]; orders: OpenOrder[]; fills: Fill[]
}
export interface AccountClosedMessage { type: 'accountClosed' }
export interface CrashingMessage { type: 'crashing'; sequence: number; hash: string }

export type Message =
  | SnapshotMessage | UpdateMessage | HeartbeatMessage | AccountMessage | AccountClosedMessage | CrashingMessage
