<div align="center">

# Replay Exchange

**A simulated stock exchange you can crash. Every order it answered survives.**

[![CI](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml/badge.svg)](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-1d62b4)
![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-1d62b4)
![React 19](https://img.shields.io/badge/React-19-1d62b4)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-1d62b4)

<img src="docs/images/demo.gif" width="900" alt="A guest joins, buys 10 shares, leaves a limit order in the book and kills the server. The page shows the state hash from before the crash, waits, and then shows the same hash after recovery, with the order still open.">

### [Open the live demo](https://sharmaram25.github.io/Stock-Exchange/)

*Join as a guest, trade, press **Crash the exchange**. The engine is killed mid-flight. Moments later the same state is back, and the page checks the hash.*

Simulated market. No real money.

</div>

## Run it

With Docker:

```bash
docker compose up --build
```

Or with only Java installed (17 or newer; it fetches JDK 25 and a throwaway PostgreSQL by itself). Build the screen once with Node 22 or newer:

```bash
npm --prefix web ci && npm --prefix web run build
./gradlew :server:demo
```

Then open <http://localhost:8080>. The [AWS guide](deploy/AWS.md) describes how to host the server; it has not been run.

Two optional profiles add a [hot standby](#a-second-machine-that-can-take-over) and [Grafana](#metrics):

```bash
docker compose --profile standby --profile monitoring up --build
```

### What the live demo is

The demo is the same Java engine, compiled to JavaScript with [TeaVM](https://teavm.org) and running in a worker thread inside your browser. Its command log lives in the browser's private file storage. It is a market of your own, with bots, so there is nothing to host and it is always on. The crash button there kills the thread, not a server process.

One test [replays the same log on the JVM and in JavaScript](browser/src/test/java/exchange/browser/SameEngineTest.java), in both directions, and compares the state hashes. The same browser tests run against both editions.

## What makes it interesting

- **Crash safety you can check yourself.** An order is on disk before it is answered. After a crash, the server replays its log to exactly the same state, down to each order's place in the queue.
- **Retries that cannot double-spend.** Every order carries a key. Send it again after a timeout, or after a crash, and you get the original answer instead of a second trade. The trading screen does this on its own: place an order while the server is down and it runs once, when the server is back.
- **A matching engine with no framework in it.** Plain Java, no runtime dependencies, no locks, no clock and no randomness. The same commands always produce the same state, which is what makes replay possible.
- **A time machine.** Because every change is in the log, you can step back to any recent command and see the book, the trade and the hash as they were at that moment.
- **Trading halts and auctions.** If a trade would move a price more than 2% within a minute, trading pauses for 15 seconds and reopens with an auction at one price for everyone, as real markets do.
- **A hot standby.** With one running, an order is on two disks before it is answered.
- **A FIX 4.4 gateway.** The protocol trading firms use, with sequence numbers, gap recovery and safe retries after a crash.
- **Tested against a second implementation.** Random command streams run through the engine and through a deliberately simple reference engine, and the two are compared after every command.

## How it works

<img src="docs/images/architecture.svg" width="900" alt="Orders and bots enter a bounded queue. One writer thread takes everything waiting, appends it to the command log with one fsync, applies it to the engine, answers, and hands events to the WebSocket publisher. From the log, a projector fills PostgreSQL and a snapshotter writes snapshots.">

One thread owns all the state. It takes whatever is waiting, writes it to an append-only log with a single fsync, and only then applies and answers it. Memory is never ahead of the disk, so there is nothing to undo after a crash.

Everything else is derived from the log. PostgreSQL can be switched off, or wiped, without stopping trading; its tables are rebuilt by replaying the log through a second engine.

[DESIGN.md](DESIGN.md) covers the log format, the invariants, the trade-offs and what happens in each kind of failure, in two pages.

### One detail worth a look

A crash can leave a half-written record at the end of the log, and it is right to cut that off. But if a bit flips in the *length* field of a record in the *middle*, that record also seems to run past the end of the file, and a naive recovery would cut off every good record after it. So each record header has a checksum of its own. The tests [cut the last record at every byte and flip every single bit in the file](engine/src/test/java/exchange/log/LogDamageTest.java) to prove that the two cases are told apart.

### Any moment, rebuilt

<img src="docs/images/time-machine.png" width="900" alt="The time machine: one command from the log, what it did, the order book right after it and the state hash at that moment.">

The time machine replays the log to the command you pick, using checkpoints so that stepping is quick. Nothing is stored for it: the log is enough.

### When prices jump

<img src="docs/images/halt.png" width="900" alt="Trading in one instrument is paused after a sudden move. A notice in the order book counts down to the reopening auction, and the ticket says what was bought before the pause.">

During a halt, orders collect without trading, so the best bid may be above the best ask. The auction then picks the price at which the most shares change hands. The rules are [in one short class](engine/src/main/java/exchange/engine/Auction.java), and the property tests check them against a second, deliberately simple version.

## A second machine that can take over

The primary sends its log to the standby byte for byte. The writer waits until the standby has a batch on its own disk before it answers anyone.

- **It knows when it is incomplete.** A standby that is still copying old history lacks orders that were answered long ago. An early version of the failover test caught exactly this, so the standby now tracks it and refuses to be promoted.
- **It refuses a different history.** An old primary that comes back with commands nobody else has is turned away, not merged or overwritten.
- **A person promotes it.** Two machines cannot tell a dead partner from a broken cable, and guessing wrong would leave two exchanges trading.
- **You choose what happens without it.** By default the exchange carries on alone and says so. With `STANDBY_REQUIRED=true` it answers nothing that is not on two disks.

```bash
docker compose exec standby touch /data/promote   # then open http://localhost:8081
```

Set the same `SESSION_KEY` for both, and guests keep their sessions.

## Trading over FIX

```
client  → 35=D  11=order-1  55=NIMBLO  54=1  38=10  40=2  44=140.00
gateway → 35=8  150=0  39=0  37=1201  151=10                 accepted
gateway → 35=8  150=F  39=1  32=4  31=140.00  151=6          4 filled at 140.00
```

Orders, cancels, execution reports, heartbeats, gap detection and resending, on port 9878. The password is the token of a guest session. After a disconnect, send unanswered orders again with the same `ClOrdID`: the engine remembers them through a crash and returns the original answer, marked as sent before. The code uses no FIX library, and is under 1,000 lines including the session layer.

## Metrics

With the `monitoring` profile, Grafana on <http://localhost:3000> shows fsync time, commands per fsync, queue depth, time spent waiting for the standby, HTTP latency and how far PostgreSQL is behind.

## The trading screen

<img src="docs/images/light.png" width="900" alt="The trading screen in light mode: instruments, candle chart, order book with depth, order ticket, balances, open orders and recent trades.">

<table>
<tr>
<td width="50%"><img src="docs/images/phone.png" alt="The trading screen on a phone, with instruments, chart and order ticket."></td>
<td width="50%"><img src="docs/images/phone-recovered.png" alt="The crash report on a phone, showing the same hash before the crash and after recovery."></td>
</tr>
<tr>
<td align="center">On a phone</td>
<td align="center">After a crash</td>
</tr>
</table>

React and TypeScript, with a hand-written SVG chart and no component library. It works with the keyboard alone, follows your light or dark setting, and never uses colour by itself to say buy or sell: there is always an arrow or a word, and rising candles are hollow. Automated accessibility checks run in CI.

Live data arrives as a snapshot followed by numbered updates. If the browser notices a missing number, it asks for a new snapshot. A slow browser gets fewer, combined updates and can never hold up the exchange.

## Measured results

<img src="docs/images/latency.svg" width="860" alt="Latency by load. The median stays below 2.5 ms up to 300,000 commands per second. The 99th percentile is 13 ms at 200,000 and 24 ms at 300,000.">

| What | Result |
|---|---|
| Engine alone, one thread | 2.9 million commands/s, p99 1.3 µs * |
| Queue, log with fsync, and engine | 200,000 commands/s, p50 2.1 ms, p99 13.0 ms, none refused |
| Whole server over HTTP | 8,000 orders/s, p50 2.1 ms, p99 7.3 ms, none refused |
| Recovering 3 million commands (208 MB) | 0.86 s with a snapshot, 1.5 s without * |

\* Measured before trading halts, replication, FIX and metrics were added, and not repeated since. The other rows are from the current version. All of it is without a standby; waiting for one has not been measured.

At 12,000 orders/s over HTTP, the latest run stalled: 269 of 84,000 orders were refused and p99 was 574 ms. An earlier version managed that step without refusals.

Measured on one laptop (Core i5-12500H, 16 GB, NVMe SSD, Windows 11), with the load generator on the same machine. The generator is open-loop, so stalls are not hidden. [Full tables, settings and commands](docs/benchmarks.md), including how the top bottleneck was found after a wrong first guess.

## Tests

| What is claimed | How it is tested |
|---|---|
| The matching rules are right | [One short case per rule](engine/src/test/java/exchange/engine/MatchingRulesTest.java) |
| No cash or shares appear or vanish, nothing goes negative, the book never crosses outside a halt, first come is first served | [1,500 random streams against the reference engine](engine/src/test/java/exchange/engine/EnginePropertyTest.java), checked after every command |
| Answered commands survive a kill | [30 kills at random moments under load](engine/src/test/java/exchange/core/CrashTest.java), then [the real server killed while guests trade](server/src/test/java/exchange/server/ServerCrashTest.java) |
| A machine can be lost, disk and all | [Eight primaries killed under load, one after another](engine/src/test/java/exchange/replica/FailoverTest.java), each replaced by its standby, then [the same with real servers](server/src/test/java/exchange/server/ServerFailoverTest.java) |
| FIX clients recover from gaps, damage and restarts | [A client written by hand](server/src/test/java/exchange/server/FixGatewayTest.java), so the gateway is not tested with its own code |
| Java and JavaScript run the same exchange | [Each replays the other's log](browser/src/test/java/exchange/browser/SameEngineTest.java) and must reach the same hash |
| Log damage is found, not hidden | [Every cut and every bit flip](engine/src/test/java/exchange/log/LogDamageTest.java) |
| Retries, live updates, rebuilt history and privacy between guests | [Integration tests](server/src/test/java/exchange/server/ServerTest.java) with a real PostgreSQL |
| Slow browsers cannot hold up the exchange | [A viewer that stops reading](server/src/test/java/exchange/server/live/SlowViewerTest.java) |
| All of it works together | [Browser tests](web/e2e/exchange.spec.ts) at 1440 px and 390 px, on both editions: join, trade, crash, recover, look back, halt |

```bash
./gradlew test                                  # all Java modules, no Docker needed
npm --prefix web test && npm --prefix web run e2e
```

## Limitations

- **Failover is manual.** Automatic failover needs a third machine to break ties. The copy is not encrypted or authenticated, so it belongs on a private network.
- **The live demo is yours alone.** Each visitor gets a separate market, limited to a 64 MB log, and it was tested in Chromium only. Trading with others needs the server.
- **FIX sessions are not stored.** Every logon starts at sequence number 1. The gateway has only been used with the tests' own client.
- **Power loss is untested.** Killing a process proves the order of operations and the recovery, not that the disk kept what it confirmed.
- **The log only grows.** It is never deleted, because history is rebuilt from it. Bots slow down when nobody is watching, and the server refuses orders before the disk is full.
- **Small feature set on purpose.** Limit, market and cancel. No short selling, margin or fees.
- **The crash button is a demonstration.** It takes the hash, tells the browsers, then halts. The unannounced kills are in the tests.

## Find your way around

| Folder | What is in it |
|---|---|
| [`engine/`](engine/src/main/java/exchange) | Matching, auctions, balances, command log, snapshots, recovery, replication and the writer thread |
| [`market/`](market/src/main/java/exchange/market) | What both editions share: listings, bots, order rules, live messages |
| [`server/`](server/src/main/java/exchange/server) | REST, WebSocket, FIX, PostgreSQL projection, guests, standby mode, metrics |
| [`browser/`](browser/src/main/java/exchange/browser) | The edition that runs in a browser |
| [`web/`](web/src) | The trading screen |
| [`docs/`](docs/benchmarks.md) | Benchmarks |
| [`deploy/`](deploy/AWS.md) | AWS guide, HTTPS setup, Prometheus and Grafana |
