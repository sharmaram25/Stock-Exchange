/** The Java engine compiled to JavaScript by `./gradlew :browser:generateJavaScript`. */
declare module '#engine' {
  interface LogFile {
    size(): number
    read(position: number, length: number): Int8Array
    append(bytes: Int8Array): void
    truncate(size: number): void
    flush(): void
  }
  export function start(file: LogFile, processId: string, page: (message: string) => void): void
  export function connect(): void
  export function tick(): void
  export function announceCrash(): void
  export function session(): string
  export function join(): string
  export function place(key: string, symbol: string, side: string, type: string, price: number, quantity: number): string
  export function cancel(key: string, order: number): string
  export function orders(): string
  export function candles(symbol: string, seconds: number): string
  export function system(): string
  export function moment(sequence: number, instrument: number): string
}
