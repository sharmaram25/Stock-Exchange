/** The Java engine compiled to JavaScript by `./gradlew :browser:generateJavaScript`. */
declare module '#engine' {
  interface LogFile {
    size(): number
    read(position: number, length: number): Int8Array
    append(bytes: Int8Array): void
    truncate(size: number): void
    flush(): void
  }
  /** What the engine calls. All text is JSON. */
  interface Host {
    message(text: string): void
    reply(request: number, text: string): void
    status(text: string): void
    send(to: number, message: Int8Array): void
  }
  export function start(
    log: LogFile, votes: LogFile, machine: number, machines: number, electionMillis: number, processId: string, host: Host,
  ): void
  /** True if there is more to catch up with, and it should be called again at once. */
  export function wake(): boolean
  export function receive(message: Int8Array): boolean
  export function stand(): void
  export function trade(): void
  export function connect(): void
  export function announceCrash(): void
  export function session(): string
  export function join(request: number): void
  export function place(
    request: number, key: string, symbol: string, side: string, type: string, price: number, quantity: number,
  ): void
  export function cancel(request: number, key: string, order: number): void
  export function orders(): string
  export function candles(symbol: string, seconds: number): string
  export function system(): string
  export function moment(sequence: number, instrument: number): string
}
