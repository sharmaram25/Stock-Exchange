package exchange.log;

import exchange.engine.Engine;
import exchange.engine.StateCodec;
import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** The files of one exchange, locked so that only one process can write them. */
public final class DataDirectory implements Closeable {

    /**
     * What recovery found and did.
     *
     * @param snapshotSequence sequence of the snapshot used, or 0 if replay started from nothing
     * @param replayed         commands applied after that snapshot
     * @param truncatedBytes   size of an unfinished last record that was cut off, usually 0
     * @param millis           time to check the whole log, load the snapshot and replay
     * @param hash             hash of the recovered state
     */
    public record Report(
            long snapshotSequence,
            long lastSequence,
            long replayed,
            long truncatedBytes,
            long logBytes,
            double millis,
            String hash) {}

    /**
     * @param engine   the state after {@code applied}
     * @param end      where the log ends, which is further when other machines have to confirm the rest
     * @param latest   the highest timestamp in the log
     */
    public record Recovered(
            Engine engine, CommandLog log, Position applied, Position end, Terms terms, long latest, Report report) {}

    private final Path directory;
    private final FileChannel lockFile;
    private final FileLock lock;
    private final SnapshotStore snapshots;

    private DataDirectory(Path directory, FileChannel lockFile, FileLock lock) {
        this.directory = directory;
        this.lockFile = lockFile;
        this.lock = lock;
        this.snapshots = new SnapshotStore(directory);
    }

    public static DataDirectory open(Path directory) throws IOException {
        Files.createDirectories(directory);
        FileChannel lockFile = FileChannel.open(
                directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            lock = lockFile.tryLock();
        } catch (OverlappingFileLockException e) {
            // Held by this same process; handled like any other holder.
        }
        if (lock == null) {
            lockFile.close();
            throw new IOException("Another exchange is already using " + directory);
        }
        return new DataDirectory(directory, lockFile, lock);
    }

    public SnapshotStore snapshots() {
        return snapshots;
    }

    public Path logFile() {
        return directory.resolve("commands.log");
    }

    /** Opens the log for a reader of its own. */
    public LogSource openLog() throws IOException {
        return LogReader.source(FileChannel.open(logFile(), StandardOpenOption.READ));
    }

    /** For an exchange on a single machine, where everything in the log counts. */
    public Recovered recover() throws IOException {
        return recover(true);
    }

    /**
     * Rebuilds the engine. Every log record is checked, but only those after the snapshot are applied.
     *
     * @param alone false on a machine of a cluster: records after the snapshot are then left for later,
     *              because the last of them may never have reached a majority
     */
    public Recovered recover(boolean alone) throws IOException {
        long started = System.nanoTime();
        CommandLog.createIfMissing(logFile());
        Optional<SnapshotStore.Snapshot> snapshot = snapshots.latest(Long.MAX_VALUE);
        Engine engine = snapshot.map(SnapshotStore.Snapshot::engine).orElseGet(Engine::new);
        long snapshotSequence = engine.lastSequence();

        long replayed = 0;
        Terms terms = new Terms();
        Position applied = snapshot.map(s -> new Position(snapshotSequence, s.logOffset())).orElse(Position.START);
        Position end;
        long latest = 0;
        long truncated;
        try (LogReader reader = LogReader.open(logFile())) {
            for (long before = reader.offset(); reader.next(); before = reader.offset()) {
                if (reader.begunTerm() > 0) {
                    terms.begin(reader.begunTerm(), new Position(reader.sequence() - 1, before));
                }
                latest = Math.max(latest, reader.timestamp());
                if (reader.sequence() > snapshotSequence && alone) {
                    engine.apply(reader.sequence(), reader.timestamp(), reader.command(), event -> {});
                    replayed++;
                } else if (reader.sequence() == snapshotSequence
                        && reader.offset() != snapshot.orElseThrow().logOffset()) {
                    throw new CorruptDataException("Snapshot " + snapshotSequence + " belongs to a different log");
                }
            }
            if (reader.sequence() < snapshotSequence) {
                throw new CorruptDataException("Command log ends at sequence " + reader.sequence()
                        + " but a snapshot exists for " + snapshotSequence + ": records are missing");
            }
            end = new Position(reader.sequence(), reader.offset());
            truncated = reader.incompleteBytes();
        }
        CommandLog log = CommandLog.openAt(logFile(), end.offset());
        double millis = (System.nanoTime() - started) / 1e6;
        return new Recovered(engine, log, alone ? end : applied, end, terms, latest, new Report(
                snapshotSequence, engine.lastSequence(), replayed, truncated, end.offset(), millis,
                StateCodec.hash(engine)));
    }

    /**
     * Writes a snapshot of the state at a log offset, built from the latest snapshot and the log after it.
     *
     * @return false if it was cancelled
     */
    public boolean snapshotUpTo(long offset, BooleanSupplier cancelled) throws IOException {
        Optional<SnapshotStore.Snapshot> latest = snapshots.latest(Long.MAX_VALUE);
        Engine engine = latest.map(SnapshotStore.Snapshot::engine).orElseGet(Engine::new);
        long from = latest.map(SnapshotStore.Snapshot::logOffset).orElse((long) LogFormat.FILE_HEADER);
        try (LogReader reader = LogReader.openAt(logFile(), from, engine.lastSequence())) {
            reader.limit(offset);
            while (reader.next()) {
                if (cancelled.getAsBoolean()) {
                    return false;
                }
                engine.apply(reader.sequence(), reader.timestamp(), reader.command(), event -> {});
            }
            snapshots.write(engine.lastSequence(), reader.offset(), StateCodec.write(engine));
        }
        return true;
    }

    /** Where a machine of a cluster remembers whom it voted for. */
    public VoteFile votes() {
        return new VoteFile(directory.resolve("vote"));
    }

    @Override
    public void close() throws IOException {
        lock.release();
        lockFile.close();
    }
}
