<div align="center">

# Replay Exchange

**A replicated stock exchange, built from the matching engine up. Kill the machine that runs it, and another takes over with every answered order.**

[![CI](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml/badge.svg)](https://github.com/sharmaram25/Stock-Exchange/actions/workflows/ci.yml)
![Java 25](https://img.shields.io/badge/Java-25-1d62b4)
![Spring Boot 4.2](https://img.shields.io/badge/Spring_Boot-4.2-1d62b4)
![React 19](https://img.shields.io/badge/React-19-1d62b4)
![TypeScript 7](https://img.shields.io/badge/TypeScript-7-1d62b4)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-1d62b4)

<img src="docs/images/demo.gif" width="920" alt="A guest buys shares and kills the leading machine. Another machine is elected, and the page shows that the state hash is the same as before the crash. Then the new leader is cut off from the others, the exchange carries on, and all three machines work out the same state.">

### [Open the live demo](https://sharmaram25.github.io/Stock-Exchange/)

*Three machines run in your browser. No sign-up, nothing to install. Trade, then kill any of them.*

Simulated market. No real money.

</div>

---

Replay Exchange matches orders, keeps every balance, and stays correct when processes die, disks hold half-written records and networks split. The parts that usually come from a library are written here: the order book, the write-ahead log, Raft consensus, a FIX 4.4 gateway, and a simulator that tries to break them all.

| | |
|---|---|
| **An engine in plain Java** | Order matching, balances, auctions, log, snapshots and consensus, with no runtime dependencies |
| **A cluster of three** | Raft: an order is on two disks before anyone hears that it was accepted |
| **Two editions of one codebase** | A Spring Boot server, and the same Java compiled to JavaScript for the live demo |
| **A simulator for disasters** | 8,000 random clusters, 127,484 crashes and 43,430 network splits in one run, with no answered order lost |
| **About 18,000 lines** | 8,800 of Java, 2,900 of TypeScript and CSS, and 6,400 of tests and benchmarks |

**Contents:** [Break it yourself](#break-it-yourself) · [Architecture](#architecture) · [Inside the system](#inside-the-system) · [How it is proven](#how-it-is-proven) · [Performance](#performance) · [Run it](#run-it) · [Limits](#limits) · [Find your way around](#find-your-way-around)

## Break it yourself

The [live demo](https://sharmaram25.github.io/Stock-Exchange/) gives you a market of your own with bots to trade against.

1. **Trade.** Press *Start trading*, then *Buy 10*. Add a limit order that waits in the book.
2. **Kill the leader.** Another machine is elected, in about a second. Your browser compares the state hash from before the crash with the new leader's.
3. **Cut the leader off.** It still runs, but it can no longer reach a majority. The other two replace it, and it follows them when it is reconnected.
4. **Take away the majority.** With one machine of three left, orders wait. Send one anyway: it runs exactly once when a second machine is back.
5. **Compare their states.** Each machine works out the state from its own log, and the hashes must match.
6. **Kill all three.** They start again from their logs.
7. **Open the time machine.** Step back through the log and see the order book as it was at any recent command.
8. **Buy 2,000 QUILLO.** The price moves too fast, trading pauses, and an auction reopens the market.

<img src="docs/images/no-majority.png" width="920" alt="One machine is stopped and one is cut off. The cluster panel says: No majority. Orders wait. The events beside it list what happened.">

*One machine killed, one cut off. The last one refuses to guess, so orders wait.*

## Architecture

<img src="docs/images/architecture.svg" width="1000" alt="Browsers, FIX clients and bots send orders to the leader, one of three machines. One writer thread takes everything waiting from a bounded queue, sends it to both followers, appends it to its log with one fsync, waits until two of three disks have it, applies it and answers. Each follower has its own log and runs the same engine. PostgreSQL, snapshots and the time machine are all rebuilt from the log.">

**The log is the exchange.** Every order, cancel and new account is a command in one numbered log. The engine is a pure function of that log: no clock, no randomness, no floating point. The same commands always give the same state, down to each order's place in the queue. That one property gives crash recovery, replication, the time machine, rebuildable history and a hash that can be compared anywhere.

**One thread writes.** It takes everything that is waiting, stores it with a single fsync, then applies and answers it. There are no locks around the state, and a busier exchange simply puts more commands into each fsync.

**Memory is never ahead of the disks.** Nothing is applied, answered or shown until a majority has stored it, so there is nothing to undo after a crash.

## Inside the system

### The matching engine

Limit, market and cancel orders with price-time priority, for five fictional companies. Cash and shares are reserved when an order enters the book, so no trade can fail for lack of funds. Prices, quantities and cash are integers, with overflow checked.

If a trade would move a price more than 2% within a minute, trading in that instrument **pauses for 15 seconds** and reopens with an **auction** at the one price that trades the most shares. The [auction rules](engine/src/main/java/exchange/engine/Auction.java) are one short class.

<img src="docs/images/halt.png" width="920" alt="Trading in one instrument is paused. The order book counts down to the reopening auction, and the ticket says what was bought before the pause.">

### The command log

An append-only file with checksums. A crash can leave half a record at the end, and it is right to cut that off. But if a bit flips in the *length* of a record in the *middle*, that record also seems to run past the end of the file, and a naive recovery would cut off every good record after it. So each record's header has a checksum of its own. The tests [cut the last record at every byte and flip every bit in the file](engine/src/test/java/exchange/log/LogDamageTest.java) to prove that the two cases are told apart.

Snapshots shorten recovery. A second engine on a background thread builds them from the log, so the writer never stops to copy the state.

### Consensus

<img src="docs/images/takeover.svg" width="1000" alt="An order is stored on the leader and a follower, then answered. The leader is killed. Machine 2 asks for votes, machine 3 agrees, and machine 2 leads the next term. The client sends its unanswered order again with the same key and it runs once. The old leader restarts, drops what nobody else had, and follows.">

[Raft](engine/src/main/java/exchange/raft/Raft.java) with leader election, log replication, trial votes so that a returning machine does not disturb a healthy leader, and leadership handover, so that a planned restart does not have to wait for an election timeout.

- **All disks work at once.** The leader sends records before its own fsync, and followers store many blocks with one fsync.
- **A leader that loses its majority steps down.** It cannot answer an order meanwhile, because the answer needs a second disk.
- **The protocol is pure code.** It has no thread, socket or clock of its own. It is handed messages and the time, which is what makes it possible to [simulate whole clusters](#a-simulator-that-tries-to-break-it).

### Orders that run exactly once

Every order carries a key chosen by the client. If the answer never arrives, the client sends the order again and gets the original answer instead of a second trade. The keys are part of the replicated state, so this works through a crash and on a different machine. The trading screen does it on its own.

### The time machine

<img src="docs/images/time-machine.png" width="920" alt="The time machine shows a past command, what it did, the order book right after it and the state hash at that moment.">

Pick any recent command and see what it did, the book right after it and the state hash. Nothing is stored for this. It replays the log, with checkpoints to make stepping quick.

### The server

- **PostgreSQL holds history only.** A [projector](server/src/main/java/exchange/server/history/Projector.java) follows the log with an engine of its own and fills the tables. Stop the database and trading goes on. Wipe it and it is rebuilt.
- **Live data is numbered.** Each browser gets a snapshot, then updates in sequence. A missing number means asking for a new snapshot. A slow browser gets fewer, combined updates and can never hold up the exchange.
- **Overload is refused, not hidden.** The queue is bounded. When it is full, an order gets a clear "try again", and sending it again is safe.
- **Guests need no account.** Sessions are signed tokens that every machine can check, with rate limits per guest.

### The FIX gateway

FIX is the protocol that trading firms use to send orders. The gateway covers logon, orders, cancels, execution reports, heartbeats, gap detection and resending, in [under 1,000 lines](server/src/main/java/exchange/server/fix) without a FIX library.

```
client  → 35=D  11=order-1  55=NIMBLO  54=1  38=10  40=2  44=140.00
gateway → 35=8  150=0  39=0  37=1201  151=10                 accepted
gateway → 35=8  150=F  39=1  32=4  31=140.00  151=6          4 filled at 140.00
```

### The edition that runs in your browser

[TeaVM](https://teavm.org) compiles the same engine, log and Raft code to JavaScript. Three worker threads each run a machine with a log file of its own in the browser's private storage, and talk to each other through message channels. The page plays the load balancer, and the one who pulls the plugs. There is no server to pay for, so the demo is always on.

A test [replays the same log on the JVM and in JavaScript](browser/src/test/java/exchange/browser/SameEngineTest.java), in both directions, and compares the state hashes.

### The trading screen

<img src="docs/images/light.png" width="920" alt="The trading screen in light mode: three machines, instruments, candle chart, order book with depth, order ticket, balances, open orders and recent trades.">

React and TypeScript, with a hand-written SVG chart and no component library. It works with the keyboard alone, follows your light or dark setting, and never uses colour by itself to say buy or sell. Automated accessibility checks run in CI.

<table>
<tr>
<td width="50%"><img src="docs/images/phone.png" alt="The trading screen on a phone, with the three machines on top."></td>
<td width="50%"><img src="docs/images/phone-recovered.png" alt="The crash report on a phone: the same hash before the crash and after all three machines were killed."></td>
</tr>
<tr>
<td align="center">On a phone</td>
<td align="center">After killing all three machines</td>
</tr>
</table>

### Watching it run

Prometheus collects metrics from every machine, and a ready-made Grafana dashboard with 14 panels shows fsync time, commands per fsync, queue depth, elections, which machine is behind and by how much, HTTP latency and how far PostgreSQL lags.

## How it is proven

### A simulator that tries to break it

Bugs in consensus hide in rare orders of events. So the [simulator](engine/src/test/java/exchange/raft/SimulatedCluster.java) runs whole clusters, with their disks and network, in one thread and in simulated time. Everything that happens comes from one random seed, so any failure can be repeated exactly.

Its disks forget what was not fsynced and tear writes in half. Its network loses, repeats, delays and reorders messages, and splits in one direction only. Machines die in the middle of a disk operation, and their clocks disagree. One run of 8,000 clusters, in 1 minute 52 seconds:

| Went wrong on purpose | | Checked | |
|---|---:|---|---:|
| Crashes | 127,484 | Orders answered | 3,555,929 |
| … inside a disk operation | 32,539 | Orders sent again | 3,235,437 |
| Torn writes | 7,559 | Terms with a leader | 103,361 |
| Network splits | 43,430 | Snapshots | 3,032,128 |
| Messages lost | 4,595,808 | Leadership handovers | 15,813 |

It checks that no term has two leaders, that no final record ever changes, that no answered order is lost or runs twice, and that all machines end in the same state.

### Would it notice a bug?

Tests that always pass prove little, so 13 bugs were planted in the Raft code, one at a time: a vote not saved to disk, an answer sent before the fsync, a majority one too small. **Twelve were caught**, by the simulator or by the [hand-played scenarios](engine/src/test/java/exchange/raft/RaftTest.java) beside it. The thirteenth lets the leader count its own copy before its fsync, but the count is only taken after the fsync, so it changes nothing.

The tests also found real bugs while this was being built:

- After loading a snapshot, a restarted machine knew more than its consensus state said was final, and failed. *Found by killing real processes. The simulator now uses snapshots too.*
- A message that arrived before a machine had finished starting stopped the thread that receives them. *Found by killing real processes.*
- A handover in the same round as new records could answer an order under the wrong term. *Found by the simulator.*

### Then with real processes

| Claim | Test |
|---|---|
| The matching rules are right | [One short case per rule](engine/src/test/java/exchange/engine/MatchingRulesTest.java) |
| No cash or shares appear or vanish, and first come is first served | [2,500 random streams](engine/src/test/java/exchange/engine/EnginePropertyTest.java) compared with a second, deliberately simple engine after every command |
| Answered orders survive a kill | [30 kills at random moments under load](engine/src/test/java/exchange/core/CrashTest.java) |
| Another machine takes over with everything | [12 kills in a cluster of three processes](engine/src/test/java/exchange/core/ClusterCrashTest.java), then their whole logs are compared |
| A planned restart hands over the lead | [Six rolling restarts](engine/src/test/java/exchange/core/HandOverTest.java) with an election timeout too long to rely on |
| The full server fails over | [The leading server is lost twice](server/src/test/java/exchange/server/ServerClusterTest.java), and a guest keeps their session, order and original answer |
| A frozen leader is replaced | [Three containers](scripts/cluster-check.sh) in CI: one killed, one paused, then all three killed |
| FIX clients recover from gaps, damage and restarts | [A client written by hand](server/src/test/java/exchange/server/FixGatewayTest.java), so the gateway is not tested with its own code |
| Slow browsers cannot hold up the exchange | [A viewer that stops reading](server/src/test/java/exchange/server/live/SlowViewerTest.java) |
| It works for a person | [Browser tests](web/e2e/exchange.spec.ts) at 1440 px and 390 px, on both editions |

## Performance

<img src="docs/images/latency.svg" width="860" alt="Latency by load on a single machine. The median stays below 2.5 ms up to 300,000 commands per second. The 99th percentile is 13 ms at 200,000 and 24 ms at 300,000.">

| One machine | Result |
|---|---|
| Engine alone, one thread | 2.9 million commands/s, p99 1.3 µs * |
| Queue, log with fsync, and engine | 200,000 commands/s, p50 2.1 ms, p99 13.0 ms, none refused |
| Whole server over HTTP | 8,000 orders/s, p50 2.1 ms, p99 7.3 ms, none refused |
| Recovering 3 million commands (208 MB) | 0.86 s with a snapshot, 1.5 s without * |

These are **single-machine results from before the cluster was built**. The log and writer have changed since and have not been measured again, and the throughput of a cluster has not been measured. Rows marked * are older still, from before trading halts and FIX. At 12,000 orders/s over HTTP that version stalled: 269 of 84,000 orders were refused and p99 was 574 ms.

| Three machines | Time until another one answers |
|---|---|
| Processes on one laptop, 300 ms election timeout | mostly 365 to 600 ms, up to about 1.1 s when a second vote was needed |
| Containers in CI, 600 ms election timeout | 1,018 ms in one run |

Measured on one laptop (Core i5-12500H, 16 GB, NVMe SSD, Windows 11), except the CI row. The load generator is open-loop, so a stall shows up in every request it delayed. [Full tables and commands](docs/benchmarks.md), including how the worst bottleneck was found after a wrong first guess.

## Run it

**Three machines, with Docker.** A load balancer finds the leader:

```bash
docker compose -f compose.cluster.yaml up --build
```

**One machine, with Docker:**

```bash
docker compose up --build
```

**Without Docker**, with Java 17 or newer and Node 22 or newer. Gradle fetches JDK 25 and a throwaway PostgreSQL:

```bash
npm --prefix web ci && npm --prefix web run build
./gradlew :server:demoCluster        # or :server:demo for one machine
```

Each opens on <http://localhost:8080>. With Docker, add `--profile monitoring` before `up` for Grafana on <http://localhost:3000>.

**The tests** need no Docker:

```bash
./gradlew test
npm --prefix web test && npm --prefix web run e2e
./gradlew :engine:test --tests '*ClusterSimulationTest' -Pseeds=8000   # the long simulation
```

## Limits

- **Power loss is untested.** Killing a process proves the order of operations and the recovery, not that a disk kept what it confirmed.
- **The cluster has only run on one computer at a time.** That shows how it survives dead, frozen and cut-off machines, not a real data centre.
- **Its members are fixed.** Machines cannot be added or removed while it runs, and traffic between them is not encrypted or authenticated, so it belongs on a private network.
- **A cut-off leader can show old prices** until it steps down, within two election timeouts. It can never confirm an order.
- **The log only grows.** History is rebuilt from it, so it is never cut short.
- **The live demo is yours alone.** Each visitor gets a separate market, limited to a 64 MB log per machine, and it was tested in Chromium only. Trading with others needs the server.
- **FIX sessions are not stored.** Every logon starts at sequence number 1, and the gateway has only met the tests' own client.
- **The feature set is small on purpose.** Limit, market and cancel. No short selling, margin or fees.

## Find your way around

| Folder | What is in it |
|---|---|
| [`engine/`](engine/src/main/java/exchange) | [Matching](engine/src/main/java/exchange/engine), [log and snapshots](engine/src/main/java/exchange/log), [Raft](engine/src/main/java/exchange/raft) and the [writer thread](engine/src/main/java/exchange/core) |
| [`market/`](market/src/main/java/exchange/market) | What both editions share: listings, bots, order rules, live messages |
| [`server/`](server/src/main/java/exchange/server) | REST, WebSocket, FIX, PostgreSQL projection, guests, metrics |
| [`browser/`](browser/src/main/java/exchange/browser) | The edition that runs in a browser |
| [`web/`](web/src) | The trading screen |
| [`deploy/`](deploy) | Load balancer, HTTPS, Prometheus and Grafana, and an AWS guide that has not been run |

New here? Start with [`Engine.java`](engine/src/main/java/exchange/engine/Engine.java), then [`Raft.java`](engine/src/main/java/exchange/raft/Raft.java), then [`SimulatedCluster.java`](engine/src/test/java/exchange/raft/SimulatedCluster.java). [DESIGN.md](DESIGN.md) covers the log format, the invariants and the trade-offs. Its section on a standby describes the two-machine version that the cluster replaced.
