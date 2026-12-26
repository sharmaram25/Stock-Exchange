// Runs the compiled exchange in Node on an ordinary file:
//   node run.mjs <engine.js> <log file> <bot rounds>
// and prints one JSON line about the state it recovered and the state it ended with.
import { copyFileSync, mkdtempSync } from 'node:fs'
import * as fs from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

const [, , source, log, rounds] = process.argv
const module = join(mkdtempSync(join(tmpdir(), 'exchange-module-')), 'engine.mjs')
copyFileSync(source, module)
const exchange = await import(pathToFileURL(module))

const file = fs.openSync(log, fs.existsSync(log) ? 'r+' : 'w+')
const size = () => fs.fstatSync(file).size
let recovery
let last
exchange.start(
  {
    size,
    read(position, length) {
      const bytes = new Int8Array(length)
      return bytes.subarray(0, fs.readSync(file, bytes, 0, length, position))
    },
    append: (bytes) => fs.writeSync(file, bytes, 0, bytes.length, size()),
    truncate: (length) => fs.ftruncateSync(file, length),
    flush: () => fs.fsyncSync(file),
  },
  'node',
  (text) => {
    last = JSON.parse(text)
    if (last.type === 'snapshot') recovery = last.recovery
  },
)
exchange.connect()

const answer = (text) => JSON.parse(text).body
let key = 0
const nextKey = () => `00000000-0000-4000-8000-${String(++key).padStart(12, '0')}`
answer(exchange.join())
for (let i = 0; i < Number(rounds); i++) {
  exchange.tick()
  if (i % 10 === 0) exchange.place(nextKey(), 'NIMBLO', i % 20 ? 'BUY' : 'SELL', 'MARKET', 0, 1)
}
const past = answer(exchange.moment(5_000, 0))
exchange.announceCrash()
console.log(JSON.stringify({ recovery, sequence: last.sequence, hash: last.hash, past: past.hash }))
