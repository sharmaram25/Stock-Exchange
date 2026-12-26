<div align="center">

# Replay Exchange

**A simulated stock exchange you can crash. Every order it answered survives.**

[![CI](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml/badge.svg)](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-1d62b4)
![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-1d62b4)
![React 19](https://img.shields.io/badge/React-19-1d62b4)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-1d62b4)

<img src="docs/images/demo.gif" width="900" alt="A guest joins, buys 10 shares, leaves a limit order in the book and kills the server. The page shows the state hash from before the crash, waits, and then shows the same hash after recovery, with the order still open.">

*Join as a guest, trade, press **Crash the exchange**. The Java process really dies. Seconds later the same state is back, and your browser checks the hash.*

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

Then open <http://localhost:8080>. There is no hosted demo yet; the [AWS guide](deploy/AWS.md) describes how to set one up.

## What makes it interesting

- **Crash safety you can check yourself.** An order is on disk before it is answered. After a crash, the server replays its log to exactly the same state, down to each order's place in the queue.
- **Retries that cannot double-spend.** Every order carries a key. Send it again after a timeout, or after a crash, and you get the original answer instead of a second trade. The trading screen does this on its own: place an order while the server is down and it runs once, when the server is back.
- **A matching engine with no framework in it.** Plain Java, no runtime dependencies, no locks, no clock and no randomness. The same commands always produce the same state, which is what makes replay possible.
- **Tested against a second implementation.** Random command streams run through the engine and through a deliberately simple reference engine, and the two are compared after every command.

## How it works

<img src="docs/images/architecture.svg" width="900" alt="Orders and bots enter a bounded queue. One writer thread takes everything waiting, appends it to the command log with one fsync, applies it to the engine, answers, and hands events to the WebSocket publisher. From the log, a projector fills PostgreSQL and a snapshotter writes snapshots.">

One thread owns all the state. It takes whatever is waiting, writes it to an append-only log with a single fsync, and only then applies and answers it. Memory is never ahead of the disk, so there is nothing to undo after a crash.

Everything else is derived from the log. PostgreSQL can be switched off, or wiped, without stopping trading; its tables are rebuilt by replaying the log through a second engine.

[DESIGN.md](DESIGN.md) covers the log format, the invariants, the trade-offs and what happens in each kind of failure, in two pages.

### One detail worth a look

A crash can leave a half-written record at the end of the log, and it is right to cut that off. But if a bit flips in the *length* field of a record in the *middle*, that record also seems to run past the end of the file, and a naive recovery would cut off every good record after it. So each record header has a checksum of its own. The tests [cut the last record at every byte and flip every single bit in the file](engine/src/test/java/exchange/log/LogDamageTest.java) to prove that the two cases are told apart.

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

<img src="docs/images/latency.svg" width="860" alt="Latency by load. The median stays below 2 ms up to 300,000 commands per second. The 99th percentile is 10 ms at 200,000 and 20 ms at 300,000.">

| What | Result |
|---|---|
| Engine alone, one thread | 2.9 million commands/s, p99 1.3 µs |
| Queue, log with fsync, and engine | 200,000 commands/s, p50 1.7 ms, p99 10.2 ms, none refused |
| Whole server over HTTP | 12,000 orders/s, p50 2.3 ms, p99 8.5 ms, none refused |
| Recovering 3 million commands (208 MB) | 0.86 s with a snapshot, 1.5 s without |

Measured on one laptop (Core i5-12500H, 16 GB, NVMe SSD, Windows 11), with the load generator on the same machine. The generator is open-loop, so stalls are not hidden. [Full tables, settings and commands](docs/benchmarks.md), including how the top bottleneck was found after a wrong first guess.

## Tests

| What is claimed | How it is tested |
|---|---|
| The matching rules are right | [One short case per rule](engine/src/test/java/exchange/engine/MatchingRulesTest.java) |
| No cash or shares appear or vanish, nothing goes negative, the book never crosses, first come is first served | [1,000 random streams against the reference engine](engine/src/test/java/exchange/engine/EnginePropertyTest.java), checked after every command |
| Answered commands survive a kill | [30 kills at random moments under load](engine/src/test/java/exchange/core/CrashTest.java), then [the real server killed while guests trade](server/src/test/java/exchange/server/ServerCrashTest.java) |
| Log damage is found, not hidden | [Every cut and every bit flip](engine/src/test/java/exchange/log/LogDamageTest.java) |
| Retries, live updates, rebuilt history and privacy between guests | [Integration tests](server/src/test/java/exchange/server/ServerTest.java) with a real PostgreSQL |
| Slow browsers cannot hold up the exchange | [A viewer that stops reading](server/src/test/java/exchange/server/live/SlowViewerTest.java) |
| All of it works together | [Browser tests](web/e2e/exchange.spec.ts) at 1440 px and 390 px: join, trade, crash, recover |

```bash
./gradlew test                                  # engine and server, no Docker needed
npm --prefix web test && npm --prefix web run e2e
```

## Limitations

- **One machine.** There is no replication or failover. If the disk is lost, so is the exchange.
- **Power loss is untested.** Killing a process proves the order of operations and the recovery, not that the disk kept what it confirmed.
- **The log only grows.** It is never deleted, because history is rebuilt from it. Bots slow down when nobody is watching, and the server refuses orders before the disk is full.
- **Small feature set on purpose.** Limit, market and cancel. No short selling, margin, fees or auctions.
- **The crash button is a demonstration.** It takes the hash, tells the browsers, then halts. The unannounced kills are in the tests.

## Find your way around

| Folder | What is in it |
|---|---|
| [`engine/`](engine/src/main/java/exchange) | Matching, balances, command log, snapshots, recovery and the writer thread |
| [`server/`](server/src/main/java/exchange/server) | REST, WebSocket, PostgreSQL projection, guests, bots, crash button |
| [`web/`](web/src) | The trading screen |
| [`docs/`](docs/benchmarks.md) | Benchmarks |
| [`deploy/`](deploy/AWS.md) | AWS guide and HTTPS setup |
