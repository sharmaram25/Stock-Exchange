import { backend } from '#backend'
import { useSyncExternalStore } from 'react'
import type { Socket } from '../backend/backend'
import { api } from '../api'
import { type Crash, carryOn } from './crash'
import { apply, type Market } from './market'
import type { Message } from './messages'

export interface FeedState {
  market: Market | null
  connected: boolean
  crash: Crash | null
}

const CRASH_KEY = 'crash-v2'
const SILENCE_LIMIT = 9_000 // the server sends something at least every 3 seconds

/** Owns the WebSocket: reconnects by itself, and asks for a new snapshot whenever a message was missed. */
class Feed {
  private state: FeedState = { market: null, connected: false, crash: loadCrash() }
  private readonly listeners = new Set<() => void>()
  private socket: Socket | null = null
  private attempts = 0
  private resyncing = false
  private watchdog = 0
  private crashingAll = false

  subscribe = (listener: () => void) => {
    this.listeners.add(listener)
    if (!this.socket) this.connect()
    return () => this.listeners.delete(listener)
  }

  getState = () => this.state

  /** Opens a new connection, which is needed after joining so that it carries the session cookie. */
  reconnect() {
    this.attempts = 0
    this.connect()
  }

  /** Kills the leader, or every machine. */
  async crash(all: boolean) {
    this.crashingAll = all
    await api.crash(all)
  }

  dismissCrash() {
    sessionStorage.removeItem(CRASH_KEY)
    this.set({ crash: null })
  }

  private connect() {
    const old = this.socket
    const socket = backend.open()
    this.socket = socket
    old?.close()
    socket.onmessage = (event) => {
      if (this.socket === socket) this.receive(JSON.parse(event.data) as Message)
    }
    socket.onclose = () => {
      if (this.socket !== socket) return
      this.set({ connected: false })
      const delay = Math.min(2_000, 150 * 2 ** this.attempts++) * (0.75 + Math.random() / 2)
      window.setTimeout(() => this.socket === socket && this.connect(), delay)
    }
    this.watch()
  }

  private receive(message: Message) {
    this.watch()
    if (message.type === 'snapshot') {
      this.attempts = 0
      this.resyncing = false
      const crash = carryOn(this.state.crash, message, Date.now())
      if (crash !== this.state.crash) saveCrash(crash)
      this.set({ crash, connected: true })
      if (crash?.next && !crash.now) void this.checkState(crash)
    } else if (message.type === 'crashing' && this.state.market) {
      const crash: Crash = {
        processId: this.state.market.processId, machine: this.state.market.machine, all: this.crashingAll,
        sequence: message.sequence, hash: message.hash, at: Date.now(), next: null, now: null,
      }
      saveCrash(crash)
      this.set({ crash })
    } else if (this.resyncing && message.type !== 'account') {
      return // these follow a message we never got; the snapshot is on its way
    }
    const market = apply(this.state.market, message)
    if (market === 'gap') {
      this.resyncing = true
      this.socket?.send('resync')
    } else if (market !== this.state.market) {
      this.set({ market })
    }
  }

  /** A new leader never was in the state from before the crash alone, but it can work it out from its log. */
  private async checkState(crash: Crash) {
    try {
      const { sequence, hash } = await api.moment(crash.sequence, 0)
      if (this.state.crash?.at !== crash.at) return
      const checked = { ...this.state.crash, now: { sequence, hash } }
      saveCrash(checked)
      this.set({ crash: checked })
    } catch {
      window.setTimeout(() => this.state.crash?.at === crash.at && !this.state.crash.now && this.checkState(crash), 1_000)
    }
  }

  private watch() {
    window.clearTimeout(this.watchdog)
    this.watchdog = window.setTimeout(() => this.connect(), SILENCE_LIMIT)
  }

  private set(change: Partial<FeedState>) {
    this.state = { ...this.state, ...change }
    this.listeners.forEach((listener) => listener())
  }
}

function saveCrash(crash: Crash | null) {
  if (crash) sessionStorage.setItem(CRASH_KEY, JSON.stringify(crash))
}

function loadCrash(): Crash | null {
  const saved = sessionStorage.getItem(CRASH_KEY)
  return saved ? (JSON.parse(saved) as Crash) : null
}

export const feed = new Feed()
export const useFeed = () => useSyncExternalStore(feed.subscribe, feed.getState)
