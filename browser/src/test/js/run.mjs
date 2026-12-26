// Runs the compiled exchange in Node on ordinary files:
//   node run.mjs <engine.js> <directory> <bot rounds> <machines>
// and prints one JSON line about what it recovered and the state it ended with. Machine 1 keeps its log in
// <directory>/commands.log, the others in <directory>/2 and <directory>/3. With three machines the leader is
// killed halfway, and replaced by a new one at the end that has to catch up.
import * as fs from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { pathToFileURL } from 'node:url'

const [, , source, directory, rounds, count] = process.argv
const size = Number(count)
const modules = fs.mkdtempSync(join(tmpdir(), 'exchange-module-'))
const machines = new Map()
let copies = 0

function open(path) {
  const file = fs.openSync(path, fs.existsSync(path) ? 'r+' : 'w+')
  const size = () => fs.fstatSync(file).size
  return {
    size,
    read(position, length) {
      const bytes = new Int8Array(length)
      return bytes.subarray(0, fs.readSync(file, bytes, 0, length, position))
    },
    append: (bytes) => fs.writeSync(file, bytes, 0, bytes.length, size()),
    truncate: (length) => fs.ftruncateSync(file, length),
    flush: () => fs.fsyncSync(file),
  }
}

/** Every machine is a module of its own, as every worker in a browser is. */
async function start(id) {
  const path = join(modules, `engine-${++copies}.mjs`)
  fs.copyFileSync(source, path)
  const engine = await import(pathToFileURL(path))
  const home = id === 1 ? directory : join(directory, String(id))
  fs.mkdirSync(home, { recursive: true })
  const machine = { engine, id, status: null, last: null, recovery: null, replies: new Map() }
  machines.set(id, machine)
  engine.start(open(join(home, 'commands.log')), open(join(home, 'votes')), id, size, 200, 'node', {
    message(text) {
      machine.last = JSON.parse(text)
      if (machine.last.type === 'snapshot') machine.recovery = machine.last.recovery
    },
    reply: (request, text) => machine.replies.set(request, JSON.parse(text)),
    status: (text) => { machine.status = JSON.parse(text) },
    send(to, bytes) {
      const copy = bytes.slice()
      setImmediate(() => {
        if (machines.get(id) === machine) machines.get(to)?.engine.receive(copy)
      })
    },
  })
  return machine
}

async function until(what, condition) {
  for (const deadline = Date.now() + 20_000; Date.now() < deadline;) {
    for (const { engine } of machines.values()) while (engine.wake());
    const found = condition()
    if (found) return found
    await sleep(size === 1 ? 0 : 1)
  }
  throw new Error(`no ${what}: ${JSON.stringify([...machines.values()].map((machine) => machine.status))}`)
}
const awaitLeader = () => until('leader', () => [...machines.values()].find((machine) => machine.status?.leads))

let requests = 0
async function ask(send) {
  const leader = await awaitLeader()
  const request = ++requests
  send(leader.engine, request)
  const { status, body } = await until('answer', () => leader.replies.get(request))
  if (status !== 200) throw new Error(JSON.stringify(body))
  return body
}

for (let id = 1; id <= size; id++) await start(id)
let leader = await awaitLeader()
leader.engine.connect()
const { recovery } = leader
const key = (number) => `00000000-0000-4000-8000-${String(number).padStart(12, '0')}`
await ask((engine, request) => engine.join(request))
const promise = (engine, request) => engine.place(request, key(0), 'NIMBLO', 'BUY', 'LIMIT', 10_000, 1)
const first = await ask(promise)

for (let i = 1; i <= Number(rounds); i++) {
  if (size > 1 && i === Number(rounds) / 2) {
    machines.delete(leader.id)
    const killed = leader.id
    leader = await awaitLeader()
    const again = await ask(promise)
    if (JSON.stringify(again) !== JSON.stringify(first)) throw new Error('A retry got a different answer')
    await start(killed)
  }
  const sequence = leader.status.sequence
  leader.engine.trade()
  await until('round', () => leader.status.sequence > sequence)
  if (i % 10 === 0) await ask((engine, request) => engine.place(request, key(i), 'NIMBLO', i % 20 ? 'BUY' : 'SELL', 'MARKET', 0, 1))
}

const past = JSON.parse(leader.engine.moment(5_000, 0)).body.hash
leader = await awaitLeader()
leader.engine.connect()
leader.engine.announceCrash()
const { sequence, hash } = leader.last
await until('agreement', () => [...machines.values()].every(({ status }) => status.sequence === sequence && status.logBytes === leader.status.logBytes))
console.log(JSON.stringify({ recovery, sequence, hash, past }))
process.exit(0)
