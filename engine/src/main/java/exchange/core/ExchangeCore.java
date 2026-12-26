package exchange.core;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.Result;
import exchange.log.CommandLog;
import exchange.log.DataDirectory;
import exchange.replica.Replicator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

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
     * @param port     where a standby may connect; 0 picks a free one
     * @param required answer nothing that a standby has not confirmed
     */
    public record ReplicaSettings(int port, boolean required) {}

    /** The end of the durable part of the log. */
    public record Position(long sequence, long offset) {}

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
    private static final long DISK_CHECK_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Config config;
    private final EventSink sink;
    private final BatchMeter meter;
    private final DataDirectory data;
    private final CommandLog log;
    private final Engine engine;
    private final DataDirectory.Report recovery;
    private final Replicator replicator;
    private final ArrayBlockingQueue<Work> queue;
    private final Thread writer;
    private final AtomicBoolean snapshotRunning = new AtomicBoolean();

    private volatile boolean stopping;
    private volatile boolean stopped;
    private volatile boolean diskLow;
    private volatile Position durable;
    private volatile long snapshotNeededFrom = Long.MAX_VALUE;
    private long lastSnapshot;
    private long nextDiskCheck = System.nanoTime();

    private ExchangeCore(Config config, EventSink sink, DataDirectory data, ReplicaSettings replica, BatchMeter meter)
            throws IOException {
        this.config = config;
        this.sink = sink;
        this.meter = meter;
        this.data = data;
        DataDirectory.Recovered recovered = data.recover();
        this.engine = recovered.engine();
        this.log = recovered.log();
        this.recovery = recovered.report();
        this.replicator = replica == null
                ? null : Replicator.listen(replica.port(), data.logFile(), log.durableOffset(), replica.required());
        this.queue = new ArrayBlockingQueue<>(config.queueCapacity());
        this.durable = new Position(engine.lastSequence(), log.durableOffset());
        this.lastSnapshot = recovery.snapshotSequence();
        this.diskLow = Files.getFileStore(config.directory()).getUsableSpace() < config.minFreeBytes();
        this.writer = Thread.ofPlatform().name("exchange-writer").unstarted(this::run);
    }

    /** Recovers from the directory's log and starts accepting commands. */
    public static ExchangeCore start(Config config, EventSink sink) throws IOException {
        return start(config, sink, null, (commands, syncNanos, confirmNanos) -> {});
    }

    /** As above, and also sends the log to a standby, unless {@code replica} is null. */
    public static ExchangeCore start(Config config, EventSink sink, ReplicaSettings replica, BatchMeter meter)
            throws IOException {
        DataDirectory data = DataDirectory.open(config.directory());
        try {
            ExchangeCore core = new ExchangeCore(config, sink, data, replica, meter);
            core.writer.start();
            return core;
        } catch (IOException | RuntimeException e) {
            data.close();
            throw e;
        }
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
        return enqueue(new Execute(command, new CompletableFuture<>())).future();
    }

    /**
     * Runs a read-only function on the writer thread, after everything queued before it. The state it sees
     * always matches {@link #durable()}: nothing is logged but not yet applied.
     */
    public <T> CompletableFuture<T> query(Function<Engine, T> question) {
        return enqueue(new Query<>(question, new CompletableFuture<>())).future();
    }

    private <W extends Work> W enqueue(W work) {
        if (stopping) {
            throw new ExchangeUnavailableException("The exchange is shutting down.");
        }
        if (!queue.offer(work)) {
            throw new ExchangeUnavailableException("The exchange is busy. Please try again.");
        }
        if (stopped) {
            abandonQueue(); // the writer may have left before seeing this
        }
        return work;
    }

    public DataDirectory.Report recovery() {
        return recovery;
    }

    /** Null if this exchange was started without replication. */
    public Replicator replicator() {
        return replicator;
    }

    /** Everything up to here is on disk and may be read from the log. */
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
                Work first = queue.poll(50, TimeUnit.MILLISECONDS);
                if (first != null) {
                    batch.add(first);
                    queue.drainTo(batch, config.maxBatch() - 1);
                    process(batch);
                    batch.clear();
                }
                checkDisk();
            }
        } catch (Throwable problem) {
            stopping = true;
            batch.forEach(work -> work.future().completeExceptionally(problem));
            config.onFatal().accept(problem);
        } finally {
            stopped = true;
            abandonQueue();
        }
    }

    private void process(List<Work> batch) throws IOException {
        long sequence = engine.lastSequence();
        // The wall clock may step backwards; time inside the exchange must not.
        long timestamp = Math.max(config.clock().getAsLong(), engine.lastTimestamp());
        long next = sequence;
        for (Work work : batch) {
            if (work instanceof Execute execute) {
                log.append(++next, timestamp, execute.command());
            }
        }
        if (next > sequence) {
            long started = System.nanoTime();
            log.sync();
            long synced = System.nanoTime();
            if (replicator != null) {
                replicator.logged(log.durableOffset());
                replicator.awaitConfirmed(log.durableOffset());
            }
            durable = new Position(next, log.durableOffset());
            meter.batch((int) (next - sequence), synced - started, System.nanoTime() - synced);
        }

        for (Work work : batch) {
            if (work instanceof Execute execute) {
                List<Event> events = new ArrayList<>();
                Result result = engine.apply(++sequence, timestamp, execute.command(), events::add);
                sink.accept(sequence, timestamp, events);
                execute.future().complete(result);
            }
        }
        // Queries go last, so the state they see is exactly the state the log would recover to.
        for (Work work : batch) {
            if (work instanceof Query<?> query) {
                query.answer(engine);
            }
        }
        if (sequence - lastSnapshot >= config.snapshotEvery()) {
            snapshot();
        }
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

    /** Finishes queued work and stops. Never needed for safety: being killed is equally fine. */
    @Override
    public void close() throws IOException {
        stopping = true;
        boolean interrupted = false;
        long patience = System.nanoTime() + CLOSE_PATIENCE_NANOS;
        while (writer.isAlive() || snapshotRunning.get()) {
            try {
                writer.join(10);
                if (replicator != null && (!writer.isAlive() || System.nanoTime() - patience > 0)) {
                    replicator.close(); // last, so the standby gets everything; or it is what we are waiting for
                }
                Thread.sleep(1);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (replicator != null) {
            replicator.close();
        }
        log.close();
        data.close();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
