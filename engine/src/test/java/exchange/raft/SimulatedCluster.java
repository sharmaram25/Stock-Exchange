package exchange.raft;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.Engine;
import exchange.engine.OrderType;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import exchange.log.LogReader;
import exchange.log.Position;
import exchange.log.Terms;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * A whole cluster and its clients on one thread and in simulated time. Everything that happens follows from
 * the seed, so a failure can be repeated exactly.
 *
 * <p>After every step it is checked that
 * <ul>
 *   <li>no term has two leaders,
 *   <li>all machines agree on every final byte of the log,
 *   <li>whatever a leader calls final is on the disks of a majority.
 * </ul>
 * and at the end, once the failures stop, that
 * <ul>
 *   <li>the cluster works again and all machines reach the same state,
 *   <li>every answer that a client got is still true, and no order ran twice,
 *   <li>an order sent after another was answered comes after it.
 * </ul>
 */
final class SimulatedCluster {
    /** What went on, to be sure that the interesting things happened. */
    static final class Statistics {
        long answers;
        long retries;
        long elections;
        long crashes;
        long crashesInside;
        long tornWrites;
        long rollbacks;
        long partitions;
        long lostMessages;
        long unknownAnswers;
        long snapshots;

        void add(Statistics other) {
            answers += other.answers;
            retries += other.retries;
            elections += other.elections;
            crashes += other.crashes;
            crashesInside += other.crashesInside;
            tornWrites += other.tornWrites;
            rollbacks += other.rollbacks;
            partitions += other.partitions;
            lostMessages += other.lostMessages;
            unknownAnswers += other.unknownAnswers;
            snapshots += other.snapshots;
        }

        @Override
        public String toString() {
            return "%d answers, %d retries, %d terms with a leader, %d crashes (%d inside a disk operation), %d torn writes, %d rollbacks, %d partitions, %d lost messages, %d unknown answers, %d snapshots"
                    .formatted(answers, retries, elections, crashes, crashesInside, tornWrites, rollbacks, partitions,
                            lostMessages, unknownAnswers, snapshots);
        }
    }

    private record Task(long at, long order, Runnable work) {}

    private final class Machine {
        final int id;
        final SimulatedDisk disk;
        /** Clocks run at slightly different speeds and show different times. */
        final double speed = 0.95 + random.nextDouble() * 0.1;
        final long wallClockError = random.nextInt(20_000) - 10_000;
        final List<Message> inbox = new ArrayList<>();
        Replica replica;
        /** The state at some position in the log, from which it starts next time. */
        byte[] snapshot = StateCodec.write(new Engine());
        Position snapshotAt = Position.START;
        /** Final bytes of this machine that were compared with the others'. */
        int compared;
        int life;
        boolean busy;
        long lastSize;

        Machine(int id) {
            this.id = id;
            this.disk = new SimulatedDisk(random, crashChance);
        }

        long now() {
            return (long) (time * speed);
        }

        void start() {
            try {
                Terms terms = new Terms();
                LogReader reader = LogReader.over(disk, 0, 0);
                long latest = 0;
                for (long before = reader.offset(); reader.next(); before = reader.offset()) {
                    if (reader.begunTerm() > 0) {
                        terms.begin(reader.begunTerm(), new Position(reader.sequence() - 1, before));
                    }
                    latest = Math.max(latest, reader.timestamp());
                }
                if (reader.offset() < disk.size()) {
                    disk.truncate(reader.offset());
                    disk.sync();
                }
                List<Integer> others = new ArrayList<>(ids);
                others.remove(Integer.valueOf(id));
                Raft raft = new Raft(new Raft.Settings(id, others, electionMillis, electionMillis / 8, blockBytes), disk,
                        new Position(reader.sequence(), reader.offset()), terms, snapshotAt.offset(), latest, disk,
                        (to, message) -> transmit(id, to, message), random, now());
                replica = new Replica(raft, StateCodec.read(snapshot), disk, snapshotAt, (sequence, at, events) -> {});
                compared = (int) Position.START.offset();
                lastSize = disk.size();
                life++;
                schedule(1, this::wake);
            } catch (IOException e) {
                throw new AssertionError(e);
            } catch (SimulatedDisk.Crash e) {
                crash();
            }
        }

        void crash() {
            replica = null;
            inbox.clear();
            disk.loseUnsynced();
            life++;
            statistics.crashes++;
            clients.stream().filter(client -> client.asked == this).forEach(Client::unanswered);
            schedule(random.nextInt(calm ? 100 : longestOutage), () -> {
                if (replica == null) {
                    start();
                }
            });
        }

        /** One round of the writer thread, soon. What arrives until then is handled together. */
        void wake() {
            if (!busy && replica != null) {
                busy = true;
                int current = life;
                schedule(random.nextInt(4), () -> {
                    busy = false;
                    if (life == current) {
                        round();
                    } else {
                        wake();
                    }
                });
            }
        }

        private void round() {
            try {
                for (Message message : List.copyOf(inbox)) {
                    replica.receive(message, now());
                }
                inbox.clear();
                replica.tick(now());
                for (Client client : clients) {
                    if (client.asked == this && !client.proposed) {
                        client.propose(this);
                    }
                }
                replica.flush(now());
                check(this);
                if (random.nextInt(snapshotEvery) == 0) {
                    snapshot = StateCodec.write(replica.engine());
                    snapshotAt = replica.applied();
                    statistics.snapshots++;
                }
                int current = life;
                schedule(5 + random.nextInt(10), () -> {
                    if (life == current) {
                        wake();
                    }
                });
            } catch (SimulatedDisk.Crash e) {
                crash();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** Sends one command at a time and does not give up until it knows the outcome. */
    private final class Client {
        final int id;
        Command command;
        /** The highest sequence anyone was told before this command was first sent. */
        long after;
        Machine asked;
        boolean proposed;
        int attempt;
        long account;

        Client(int id) {
            this.id = id;
        }

        void next() {
            if (calm && !finalRound) {
                command = null;
                return;
            }
            command = newCommand();
            after = highestAnswered;
            ask();
        }

        private Command newCommand() {
            if (account == 0) {
                return id == 0 && !listed ? new ListInstrument("ACME", "Acme", 100, 0, 0)
                        : new OpenAccount(AccountKind.GUEST, "c" + id, 1_000_000, List.of(1_000L), 1 << 20);
            }
            UUID key = new UUID(random.nextLong(), random.nextLong());
            return random.nextInt(5) == 0
                    ? new CancelOrder(account, key, Math.max(1, highestAnswered - random.nextInt(20)))
                    : new PlaceOrder(account, key, 0, random.nextBoolean() ? Side.BUY : Side.SELL, OrderType.LIMIT,
                            95 + random.nextInt(11), 1 + random.nextInt(9));
        }

        void ask() {
            Machine leader = machines.stream()
                    .filter(machine -> machine.replica != null && machine.replica.leads())
                    .findAny().orElse(null);
            // Usually the right one, sometimes one that only believes it leads.
            asked = random.nextInt(5) == 0 || leader == null
                    ? machines.get(random.nextInt(machines.size())) : leader;
            proposed = false;
            attempt++;
            int current = attempt;
            asked.wake();
            schedule(300 + random.nextInt(1_200), () -> {
                if (attempt == current && command != null) {
                    unanswered();
                }
            });
        }

        void unanswered() {
            asked = null;
            attempt++;
            int current = attempt;
            schedule(20 + random.nextInt(200), () -> {
                if (attempt == current && command != null) {
                    statistics.retries++;
                    if (command instanceof Command.Trader) {
                        ask();
                    } else {
                        next(); // these have no key, so a retry is a new command
                    }
                }
            });
        }

        void propose(Machine machine) {
            if (!machine.replica.leads()) {
                unanswered();
                return;
            }
            proposed = true;
            int current = attempt;
            Command sent = command;
            machine.replica.propose(time + machine.wallClockError, sent, new Replica.Answer() {
                @Override
                public void result(Result result) {
                    answered.put(sent, result);
                    highestAnswered = Math.max(highestAnswered, result.sequence());
                    if (result.sequence() <= after) {
                        throw violation("command " + sent + " was sent after sequence " + after
                                + " was answered, but got " + result.sequence());
                    }
                    if (attempt != current) {
                        return; // too late, it is already being sent again
                    }
                    statistics.answers++;
                    if (sent instanceof ListInstrument) {
                        listed = true;
                    } else if (sent instanceof OpenAccount && result.accepted()) { // not before the listing
                        account = result.sequence();
                    }
                    command = null;
                    asked = null;
                    attempt++;
                    schedule(random.nextInt(60), Client.this::next);
                }

                @Override
                public void unknown() {
                    statistics.unknownAnswers++;
                    if (attempt == current) {
                        unanswered();
                    }
                }
            });
        }
    }

    final Statistics statistics = new Statistics();
    private final long seed;
    private final Random random;
    private final double crashChance;
    private final double lossChance;
    private final int longestDelay;
    /** In rounds, on average. */
    private final int snapshotEvery;
    private final int electionMillis;
    /** Some machines are back before anyone noticed, and may vote again in the same election. */
    private final int longestOutage;
    /** New leaders tend to die at once, which leaves records of many terms on few disks. */
    private final boolean cursed;
    /** Often tiny, so that a leader can die halfway through sending what others lack. */
    private final int blockBytes;
    private final List<Integer> ids = new ArrayList<>();
    private final List<Machine> machines = new ArrayList<>();
    private final List<Client> clients = new ArrayList<>();
    private final PriorityQueue<Task> tasks = new PriorityQueue<>((a, b) ->
            a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.order, b.order));
    private final Set<Integer> cut = new HashSet<>();
    private final Map<Long, Integer> leaders = new HashMap<>();
    private final Map<Command, Result> answered = new HashMap<>();
    private byte[] finalBytes = new byte[1 << 14];
    private int finalSize = (int) Position.START.offset();
    private long highestAnswered;
    private boolean listed;
    private boolean calm;
    private boolean finalRound;
    private long time;
    private long scheduled;

    SimulatedCluster(long seed, int size) {
        this.seed = seed;
        this.random = new Random(seed);
        // Some runs are quiet, some are a nightmare.
        this.crashChance = random.nextInt(3) == 0 ? 0 : Math.pow(10, -2 - random.nextDouble() * 2);
        this.lossChance = random.nextInt(3) == 0 ? 0 : random.nextDouble() * 0.2;
        this.blockBytes = random.nextInt(2) == 0 ? 1 << 18 : 1 + random.nextInt(2_000);
        this.longestDelay = random.nextInt(3) == 0 ? 200 : 10;
        this.electionMillis = longestDelay + 100 + random.nextInt(400);
        this.longestOutage = random.nextInt(3) == 0 ? 100 : 3_000;
        this.cursed = random.nextInt(3) == 0;
        this.snapshotEvery = random.nextInt(3) == 0 ? 1_000_000 : 1 + random.nextInt(200);
        for (int id = 1; id <= size; id++) {
            ids.add(id);
        }
        ids.forEach(id -> machines.add(new Machine(id)));
        System.arraycopy(machines.getFirst().disk.bytes(0, finalSize), 0, finalBytes, 0, finalSize);
        for (int i = 0; i < 3; i++) {
            clients.add(new Client(i));
        }
    }

    /** Lets it run with failures, then without, and checks everything. */
    void run(long millis) {
        machines.forEach(Machine::start);
        clients.forEach(client -> schedule(random.nextInt(500), client::next));
        schedule(random.nextInt(2_000), this::trouble);
        runUntil(millis);
        calm = true;
        cut.clear();
        machines.forEach(machine -> machine.disk.calm = true);
        runUntil(time + 10_000);
        checkOutcome();
    }

    private void runUntil(long end) {
        while (!tasks.isEmpty() && tasks.peek().at <= end) {
            Task task = tasks.poll();
            time = task.at;
            try {
                task.work.run();
            } catch (IllegalStateException | IllegalArgumentException e) {
                throw new AssertionError("seed " + seed + " at " + time + " ms: " + e.getMessage(), e);
            }
        }
        time = end;
    }

    private void schedule(long delay, Runnable work) {
        tasks.add(new Task(time + delay, scheduled++, work));
    }

    /** Something goes wrong every now and then. */
    private void trouble() {
        if (calm) {
            return;
        }
        switch (random.nextInt(6)) {
            case 5 -> machines.stream().filter(machine -> machine.replica != null && machine.replica.leads())
                    .findAny().ifPresent(leader -> { // it keeps on logging what will never be final
                        statistics.partitions++;
                        ids.forEach(other -> cut.addAll(List.of(link(leader.id, other), link(other, leader.id))));
                    });
            case 0, 1 -> {
                Machine victim = machines.get(random.nextInt(machines.size()));
                if (victim.replica != null) {
                    victim.crash();
                }
            }
            case 2 -> { // the leader, because that is what hurts
                machines.stream().filter(machine -> machine.replica != null && machine.replica.leads())
                        .findAny().ifPresent(Machine::crash);
            }
            case 3 -> {
                statistics.partitions++;
                int side = random.nextInt(1 << machines.size());
                boolean oneWay = random.nextInt(4) == 0;
                for (int from : ids) {
                    for (int to : ids) {
                        boolean apart = (side >> from - 1 & 1) != (side >> to - 1 & 1);
                        if (apart && (!oneWay || (side >> from - 1 & 1) == 1)) {
                            cut.add(link(from, to));
                        }
                    }
                }
            }
            default -> cut.clear();
        }
        schedule(100 + random.nextInt(2_500), this::trouble);
    }

    private static int link(int from, int to) {
        return from * 100 + to;
    }

    private void transmit(int from, int to, Message message) {
        int copies = !calm && random.nextInt(20) == 0 ? 2 : 1;
        for (int i = 0; i < copies; i++) {
            if (cut.contains(link(from, to)) || !calm && random.nextDouble() < lossChance) {
                statistics.lostMessages++;
                continue;
            }
            Message arriving = Message.decode(Message.encode(message));
            schedule(1 + random.nextInt(longestDelay), () -> {
                Machine machine = machines.get(to - 1);
                if (machine.replica != null && !cut.contains(link(from, to))) {
                    machine.inbox.add(arriving);
                    machine.wake();
                }
            });
        }
    }

    private AssertionError violation(String what) {
        return new AssertionError("seed " + seed + " at " + time + " ms: " + what);
    }

    private void check(Machine machine) {
        Raft raft = machine.replica.raft();
        if (raft.role() == Raft.Role.LEADER) {
            Integer other = leaders.putIfAbsent(raft.term(), machine.id);
            if (other == null) {
                statistics.elections++;
                if (cursed && !calm && random.nextInt(3) > 0) {
                    int current = machine.life;
                    schedule(random.nextInt(longestDelay * 3), () -> {
                        if (machine.life == current && machine.replica != null) {
                            machine.crash();
                        }
                    });
                }
            } else if (other != machine.id) {
                throw violation("term " + raft.term() + " has two leaders, " + other + " and " + machine.id);
            }
        }
        if (machine.disk.size() < machine.lastSize) {
            statistics.rollbacks++;
        }
        machine.lastSize = machine.disk.size();

        int committed = (int) raft.committed();
        if (committed > machine.compared) {
            byte[] mine = machine.disk.bytes(machine.compared, committed);
            int known = Math.min(committed, finalSize);
            if (known > machine.compared
                    && !Arrays.equals(mine, 0, known - machine.compared, finalBytes, machine.compared, known)) {
                throw violation("machine " + machine.id + " disagrees about final records before byte " + known);
            }
            if (committed > finalSize) {
                if (finalBytes.length < committed) {
                    finalBytes = Arrays.copyOf(finalBytes, committed * 2);
                }
                System.arraycopy(mine, 0, finalBytes, machine.compared, mine.length);
                int from = finalSize;
                finalSize = committed;
                byte[] added = Arrays.copyOfRange(finalBytes, from, committed);
                long copies = machines.stream()
                        .filter(other -> Arrays.equals(added, other.disk.safeBytes(from, committed))).count();
                if (copies * 2 <= machines.size()) {
                    throw violation("final records are on only " + copies + " disks");
                }
            }
            machine.compared = committed;
        }
    }

    private void checkOutcome() {
        // Something new must work, for every client.
        finalRound = true;
        long before = statistics.answers;
        clients.forEach(client -> {
            if (client.command == null) {
                client.next();
            }
        });
        runUntil(time + 3_000);
        if (statistics.answers < before + clients.size()) {
            throw violation("the cluster did not recover: blocks of " + blockBytes + " bytes, delays up to "
                    + longestDelay + " ms, " + machines.stream().map(machine -> machine.replica == null ? "down"
                            : machine.replica.raft().role() + " in term " + machine.replica.raft().term() + " applied "
                                    + machine.replica.applied() + " of " + machine.disk.size()).toList());
        }
        finalRound = false;
        runUntil(time + 3_000);

        Engine replay = new Engine();
        Map<Command, Result> first = new HashMap<>();
        Set<UUID> executed = new HashSet<>();
        try {
            LogReader reader = LogReader.over((into, position) -> {
                int length = (int) Math.min(into.remaining(), finalSize - position);
                if (length <= 0) {
                    return -1;
                }
                into.put(finalBytes, (int) position, length);
                return length;
            }, 0, 0);
            while (reader.next()) {
                Command command = reader.command();
                boolean[] effect = new boolean[1];
                Result result = replay.apply(reader.sequence(), reader.timestamp(), command, event -> effect[0] = true);
                if (command instanceof Command.Trader trader && effect[0] && !executed.add(trader.key())) {
                    throw violation("ran twice: " + command);
                }
                if (command instanceof Command.Trader) {
                    first.putIfAbsent(command, result);
                } else {
                    first.merge(command, result, (a, b) -> answered.containsValue(a) ? a : b);
                }
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        answered.forEach((command, result) -> {
            if (command instanceof Command.Trader && !result.equals(first.get(command))) {
                throw violation("answered " + command + " with " + result + " but the log says " + first.get(command));
            }
        });
        String hash = StateCodec.hash(replay);
        for (Machine machine : machines) {
            if (machine.replica == null) {
                throw violation("machine " + machine.id + " is down");
            }
            if (!hash.equals(StateCodec.hash(machine.replica.engine()))) {
                throw violation("machine " + machine.id + " is at " + machine.replica.applied() + " of " + finalSize
                        + " and has a different state");
            }
            statistics.crashesInside += machine.disk.crashesInside;
            statistics.tornWrites += machine.disk.tornWrites;
        }
    }
}
