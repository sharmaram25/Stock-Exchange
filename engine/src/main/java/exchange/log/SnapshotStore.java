package exchange.log;

import exchange.engine.Engine;
import exchange.engine.StateCodec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Snapshot files, one per sequence. A file is written under a temporary name, fsynced and then renamed,
 * so a crash can leave a stray temporary file but never a half-written snapshot. A snapshot is only a
 * shortcut: if one is damaged it is ignored, because the log can always rebuild the same state.
 *
 * <pre>file = magic (4) | version (4) | log offset (8) | SHA-256 of log offset and state (32) | state</pre>
 */
public final class SnapshotStore {
    private static final int MAGIC = 0x52504C53; // "RPLS"
    private static final int VERSION = 2;
    private static final int HEADER = 48;
    private static final int KEEP = 2;

    /** @param logOffset where the log continues after the last command contained in the engine */
    public record Snapshot(Engine engine, long logOffset) {}

    private final Path directory;

    public SnapshotStore(Path directory) {
        this.directory = directory;
    }

    public void write(long sequence, long logOffset, byte[] state) throws IOException {
        ByteBuffer file = ByteBuffer.allocate(HEADER + state.length);
        file.putInt(MAGIC).putInt(VERSION).putLong(logOffset).put(digest(logOffset, state)).put(state).flip();

        Path target = path(sequence);
        Path temporary = directory.resolve(target.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(
                temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            while (file.hasRemaining()) {
                channel.write(file);
            }
            channel.force(true);
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Directories.sync(directory);
    }

    /** The newest undamaged snapshot at or before {@code maxSequence}. */
    public Optional<Snapshot> latest(long maxSequence) throws IOException {
        for (long sequence : sequences()) {
            if (sequence <= maxSequence) {
                Optional<Snapshot> snapshot = read(sequence);
                if (snapshot.isPresent()) {
                    return snapshot;
                }
            }
        }
        return Optional.empty();
    }

    /** Deletes old snapshots, except the one a reader still at {@code neededSequence} would start from. */
    public void prune(long neededSequence) throws IOException {
        List<Long> sequences = sequences();
        long needed = sequences.stream().filter(s -> s <= neededSequence).findFirst().orElse(-1L);
        for (long sequence : sequences.stream().skip(KEEP).toList()) {
            if (sequence != needed) {
                Files.deleteIfExists(path(sequence));
            }
        }
    }

    /** Newest first. */
    List<Long> sequences() throws IOException {
        try (var files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString())
                    .filter(name -> name.matches("snapshot-\\d+\\.bin"))
                    .map(name -> Long.parseLong(name.substring(9, name.length() - 4)))
                    .sorted(Comparator.reverseOrder())
                    .toList();
        }
    }

    Path path(long sequence) {
        return directory.resolve("snapshot-%019d.bin".formatted(sequence));
    }

    private Optional<Snapshot> read(long sequence) throws IOException {
        byte[] bytes = Files.readAllBytes(path(sequence));
        if (bytes.length < HEADER) {
            return Optional.empty();
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        if (in.getInt() != MAGIC || in.getInt() != VERSION) {
            return Optional.empty();
        }
        long logOffset = in.getLong();
        byte[] expected = new byte[32];
        in.get(expected);
        byte[] state = Arrays.copyOfRange(bytes, HEADER, bytes.length);
        if (!Arrays.equals(expected, digest(logOffset, state))) {
            return Optional.empty();
        }
        Engine engine = StateCodec.read(state);
        return engine.lastSequence() == sequence ? Optional.of(new Snapshot(engine, logOffset)) : Optional.empty();
    }

    private static byte[] digest(long logOffset, byte[] state) {
        return StateCodec.sha256(
                ByteBuffer.allocate(8 + state.length).putLong(logOffset).put(state).array());
    }
}
