package exchange.core;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.Result;
import exchange.log.CommandLog;
import exchange.log.DataDirectory;
import exchange.log.LogStore;
import exchange.log.Position;
import exchange.raft.Message;
import exchange.raft.Raft;
import exchange.raft.Replica;
import exchange.raft.TcpNetwork;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Owns the engine and the only thread allowed to touch it. That thread takes whatever has queued up,
 * writes it to the log with one fsync, and only then applies, answers and publishes each command. State
 * in memory is therefore never ahead of the disk.
 */
public final class ExchangeCore implements AutoCloseable {

    /**
     * @param queueCapacity  commands that may wait; beyond this they are refused
     * @param maxBatch       most commands covered by one fsync
     * @param snapshotEvery  commands between snapshots
     * @param minFreeBytes   refuse new commands when the disk has less space than this
     * @param clock          stamps commands, in epoch milliseconds
     * @param onFatal        must end the process; called when continuing could break a promise
     */
    public record Config(
            Path directory,
            int queueCapacity,
            int maxBatch,
            long snapshotEvery,
            long minFreeBytes,
            LongSupplier clock,
            Consumer<Throwable> onFatal) {

        public static Config defaults(Path directory) {
            return new Config(directory, 8_192, 1_024, 1_000_000, 256L << 20, System::currentTimeMillis, problem -> {
                problem.printStackTrace();
                Runtime.getRuntime().halt(70);
            });
        }
    }

    /**
     * The other machines of a cluster.
     *
     * @param self           this machine's number; each machine has a different one, from 1
     * @param port           where the others reach this one
     * @param others         where to reach them, by number
     * @param electionMillis how long the leader may be silent before the others replace it
     */
    public record Cluster(int self, int port, Map<Integer, Supplier<InetSocketAddress>> others, int electionMillis) {
        public Cluster {
            others = Map.copyOf(others);
        }
    }

    private sealed interface Work {
        CompletableFuture<?> future();
    }

    private record Execute(Command command, CompletableFuture<Result> future) implements Work {}

    private record Query<T>(Function<Engine, T> question, CompletableFuture<T> future) implements Work {
        void answer(Engine engine) {
            try {
                future.complete(question.apply(engine));
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
            }
        }
    }

    private static final long CLOSE_PATIENCE_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long STATUS_MILLIS = 50;
    private static final int HEARTBEATS_PER_ELECTION = 8;
    /** Commands logged here that a majority has not confirmed. More than this and new ones are refused. */
    private static final int MOST_WAITING = 1 << 16;
    private static final int BLOCK_BYTES = 1 << 18;
    private static final int INBOX = 1 << 10;
    private static final long DISK_CHECK_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Only gets the writer to look at its messages. */
    private static final Query<Void> WAKE = new Query<>(engine -> null, new CompletableFuture<>());

    private final Config config;
    private final BatchMeter meter;
    private final DataDirectory data;
    private final CommandLog log;
    private final Replica replica;
    private final Cluster cluster;
    private final TcpNetwork network;
    private final DataDirectory.Report recovery;
    private final ArrayBlockingQueue<Work> queue;
    private final ArrayBlockingQueue<Message> messages = new ArrayBlockingQueue<>(INBOX);
    private final Thread writer;
    private final AtomicBoolean snapshotRunning = new AtomicBoolean();

    private volatile boolean stopping;
    private volatile boolean stopped;
    private volatile boolean diskLow;
    private volatile Position durable;
    private volatile ClusterStatus status;
    private volatile long snapshotNeededFrom = Long.MAX_VALUE;
    private long lastSnapshot;
    private long nextDiskCheck = System.nanoTime();
    private long nextStatus;
    private int commandsInBatch;

    private ExchangeCore(Config config, EventSink sink, DataDirectory data, Cluster cluster, BatchMeter meter)
            throws IOException {
        this.config = config;
        this.data = data;
        this.cluster = cluster;
        this.meter = meter;
        this.queue = new ArrayBlockingQueue<>(config.queueCapacity()); // before the network, which fills it
        DataDirectory.Recovered recovered = data.recover(cluster == null);
        this.log = recovered.log();
        this.recovery = recovered.report();
        this.durable = recovered.applied();
        this.network = cluster == null
                ? null : new TcpNetwork(cluster.self(), cluster.port(), cluster.others(), this::receive);
        Raft.Settings settings = cluster == null ? Raft.Settings.ALONE : new Raft.Settings(
                cluster.self(), cluster.others().keySet().stream().sorted().toList(), cluster.electionMillis(),
                cluster.electionMillis() / HEARTBEATS_PER_ELECTION, BLOCK_BYTES);
        Raft raft = new Raft(settings, new TimedLog(), recovered.end(), recovered.terms(),
                recovered.applied().offset(), recovered.latest(), data.votes(), network, new Random(), millis());
        this.replica = new Replica(raft, recovered.engine(), log, recovered.applied(),
                (sequence, timestamp, events) -> {
                    durable = replica().applied(); // before anyone hears of the command
                    sink.accept(sequence, timestamp, events);
                });
        updateStatus(millis());
        this.lastSnapshot = recovery.snapshotSequence();
        this.diskLow = Files.getFileStore(config.directory()).getUsableSpace() < config.minFreeBytes();
        this.writer = Thread.ofPlatform().name("exchange-writer").unstarted(this::run);
    }

    /** Recovers from the directory's log and starts accepting commands. */
    public static ExchangeCore start(Config config, EventSink sink) throws IOException {
        return start(config, sink, null, BatchMeter.NONE);
    }

    /**
     * As above, on one machine of a cluster unless {@code cluster} is null. In a cluster, only the leader
     * accepts commands, and only once {@link #status()} says that this machine is it.
     */
    public static ExchangeCore start(Config config, EventSink sink, Cluster cluster, BatchMeter meter)
            throws IOException {
        DataDirectory data = DataDirectory.open(config.directory());
        try {
            ExchangeCore core = new ExchangeCore(config, sink, data, cluster, meter);
            core.writer.start();
            return core;
        } catch (IOException | RuntimeException e) {
            data.close();
            throw e;
        }
    }

    private Replica replica() {
        return replica;
    }

    private static long millis() {
        return System.nanoTime() / 1_000_000;
    }

    /**
     * Queues a command. The future completes once the command is durable and applied; if it fails instead,
     * the outcome is unknown and the caller should retry with the same key.
     *
     * @throws ExchangeUnavailableException if the command was refused and will not run
     */
    public CompletableFuture<Result> submit(Command command) {
        if (diskLow) {
            throw new ExchangeUnavailableException("The exchange is out of storage and is not accepting commands.");
        }
        if (!status.leads()) {
            throw notLeading();
        }
        return enqueue(new Execute(command, new CompletableFuture<>())).future();
    }

    /**
     * Runs a read-only function on the writer thread. The state it sees always matches {@link #durable()}.
     * In a cluster that is this machine's copy, which may be a moment behind the leader's.
     */
    public <T> CompletableFuture<T> query(Function<Engine, T> question) {
        return enqueue(new Query<>(question, new CompletableFuture<>())).future();
    }

    private <W extends Work> W enqueue(W work) {
        if (stopping) {
            throw new ExchangeUnavailableException("The exchange is shutting down.");
        }
        if (!queue.offer(work)) {
            throw busy();
        }
        if (stopped) {
            abandonQueue(); // the writer may have left before seeing this
        }
        return work;
    }

    public DataDirectory.Report recovery() {
        return recovery;
    }

    /** Null unless this is one machine of a cluster. */
    public ClusterStatus cluster() {
        return cluster == null ? null : status;
    }

    /** Whether commands are accepted here. Always true without a cluster. */
    public boolean leads() {
        return status.leads();
    }

    /** Everything up to here is final, applied, and may be read from the log. */
    public Position durable() {
        return durable;
    }

    public DataDirectory data() {
        return data;
    }

    public int queued() {
        return queue.size();
    }

    /** Tells the core that a log reader has reached this sequence, so older snapshots are not needed for it. */
    public void readerReached(long sequence) {
        snapshotNeededFrom = sequence;
    }

    // ---------------------------------------------------------------- writer thread

    private void run() {
        List<Work> batch = new ArrayList<>(config.maxBatch());
        try {
            while (!stopping || !queue.isEmpty()) {
                round(batch);
            }
            for (long giveUp = System.nanoTime() + CLOSE_PATIENCE_NANOS;
                    replica.waiting() > 0 && System.nanoTime() - giveUp < 0; ) {
                round(batch);
            }
            // Others should not have to notice first that this machine is gone.
            boolean asked = replica.raft().handOver(millis());
            for (long giveUp = System.nanoTime() + CLOSE_PATIENCE_NANOS;
                    asked && replica.raft().role() == Raft.Role.LEADER && System.nanoTime() - giveUp < 0; ) {
                round(batch);
            }
        } catch (Throwable problem) {
            stopping = true;
            batch.forEach(work -> work.future().completeExceptionally(problem));
            config.onFatal().accept(problem);
        } finally {
            stopped = true;
            replica.giveUp();
            abandonQueue();
        }
    }

    private void round(List<Work> batch) throws IOException, InterruptedException {
        long patience = Math.clamp(replica.raft().nextTick(millis()) - millis(), 1, 50);
        Work first = messages.isEmpty() && !replica.isBehind() ? queue.poll(patience, TimeUnit.MILLISECONDS) : queue.poll();
        if (first != null) {
            batch.add(first);
            queue.drainTo(batch, config.maxBatch() - 1);
        }
        process(batch);
        batch.clear();
        checkDisk();
    }

    private void process(List<Work> batch) throws IOException {
        long now = millis();
        for (int i = 0; i < INBOX && !messages.isEmpty(); i++) {
            replica.receive(messages.poll(), now);
        }
        replica.tick(now);

        int commands = 0;
        long started = System.nanoTime();
        long time = config.clock().getAsLong();
        for (Work work : batch) {
            if (work instanceof Execute execute) {
                if (!replica.leads()) {
                    execute.future().completeExceptionally(notLeading());
                } else if (replica.waiting() >= MOST_WAITING) {
                    execute.future().completeExceptionally(busy());
                } else {
                    replica.propose(time, execute.command(), new Reply(execute.future(), commands++ == 0 ? started : 0));
                }
            }
        }
        commandsInBatch = commands;
        replica.flush(now);

        // Queries go last, so the state they see is exactly the state the log would recover to.
        for (Work work : batch) {
            if (work instanceof Query<?> query) {
                query.answer(replica.engine());
            }
        }
        updateStatus(now);
        if (durable.sequence() - lastSnapshot >= config.snapshotEvery()) {
            snapshot();
        }
    }

    /** @param since when the batch was logged, for the first command in it, or else 0 */
    private final class Reply implements Replica.Answer {
        private final CompletableFuture<Result> future;
        private final long since;

        Reply(CompletableFuture<Result> future, long since) {
            this.future = future;
            this.since = since;
        }

        @Override
        public void result(Result result) {
            if (since != 0) {
                meter.answered(System.nanoTime() - since);
            }
            future.complete(result);
        }

        @Override
        public void unknown() {
            future.completeExceptionally(new ExchangeUnavailableException(
                    "This machine stopped being the leader. Send the same command again to learn what happened."));
        }
    }

    /** Measures the fsyncs. */
    private final class TimedLog implements LogStore {
        @Override
        public void sync() throws IOException {
            long started = System.nanoTime();
            log.sync();
            meter.synced(commandsInBatch, System.nanoTime() - started);
        }

        @Override
        public long size() {
            return log.size();
        }

        @Override
        public int read(ByteBuffer into, long position) throws IOException {
            return log.read(into, position);
        }

        @Override
        public void append(ByteBuffer records) throws IOException {
            log.append(records);
        }

        @Override
        public void truncate(long size) throws IOException {
            log.truncate(size);
        }
    }

    /** Called by the network's threads. Waits when the writer is behind, which slows the sender down. */
    private void receive(Message message) throws InterruptedException {
        messages.put(message);
        queue.offer(WAKE); // if there is no room, the writer is awake anyway
    }

    private void updateStatus(long now) {
        Raft raft = replica.raft();
        ClusterStatus before = status;
        if (before != null && before.leads() == replica.leads() && before.term() == raft.term()
                && before.leader() == raft.leader() && now < nextStatus) {
            return;
        }
        nextStatus = now + STATUS_MILLIS;
        status = ClusterStatus.of(cluster == null ? 1 : cluster.self(), replica, now);
    }

    private static ExchangeUnavailableException notLeading() {
        return new ExchangeUnavailableException("This machine is not the leader of the cluster.");
    }

    private static ExchangeUnavailableException busy() {
        return new ExchangeUnavailableException("The exchange is busy. Please try again.");
    }

    /**
     * Starts a snapshot without pausing this thread: another one builds the state from the previous
     * snapshot and the log, just as recovery would, and never looks at the live engine.
     */
    private void snapshot() {
        if (!snapshotRunning.compareAndSet(false, true)) {
            return; // the previous one is still being written
        }
        Position target = durable;
        lastSnapshot = target.sequence();
        Thread.ofPlatform().name("exchange-snapshot").daemon().start(() -> {
            try {
                if (data.snapshotUpTo(target.offset(), () -> stopping)) {
                    data.snapshots().prune(snapshotNeededFrom);
                }
            } catch (IOException e) {
                // Only makes the next recovery slower, so the exchange keeps running.
                System.getLogger("exchange").log(System.Logger.Level.WARNING, "Could not write snapshot", e);
            } finally {
                snapshotRunning.set(false);
            }
        });
    }

    private void checkDisk() throws IOException {
        if (System.nanoTime() - nextDiskCheck >= 0) {
            diskLow = Files.getFileStore(config.directory()).getUsableSpace() < config.minFreeBytes();
            nextDiskCheck = System.nanoTime() + DISK_CHECK_NANOS;
        }
    }

    private void abandonQueue() {
        for (Work work; (work = queue.poll()) != null; ) {
            work.future().completeExceptionally(new ExchangeUnavailableException("The exchange is shutting down."));
        }
    }

    /**
     * Finishes queued work, hands the leadership to another machine if there is one, and stops. Never needed
     * for safety: being killed is equally fine.
     */
    @Override
    public void close() throws IOException {
        stopping = true;
        boolean interrupted = false;
        while (writer.isAlive() || snapshotRunning.get()) {
            try {
                writer.join(10);
                Thread.sleep(1);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (network != null) {
            network.close(); // after the writer, so the others still get its last records
        }
        log.close();
        data.close();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
