package exchange.log;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What recovery does with a damaged log or snapshot. */
class LogDamageTest {
    private static final List<Command> COMMANDS = List.of(
            new Command.ListInstrument("ACME", "Acme Rockets"),
            new Command.OpenAccount(AccountKind.GUEST, "a", 1_000, List.of(50L), 100),
            new Command.OpenAccount(AccountKind.BOT, "b", 1_000, List.of(50L), 100),
            new Command.PlaceOrder(2, new UUID(1, 1), 0, Side.BUY, OrderType.LIMIT, 10, 5),
            new Command.PlaceOrder(3, new UUID(1, 2), 0, Side.SELL, OrderType.MARKET, 0, 3),
            new Command.CancelOrder(2, new UUID(1, 3), 4));

    @TempDir
    Path directory;

    private Path log;
    private byte[] intact;
    /** Where each record ends; index 0 is the start of the first. */
    private final List<Integer> boundaries = new ArrayList<>();
    /** State hash after each sequence. */
    private final List<String> hashes = new ArrayList<>();

    @BeforeEach
    void writeLog() throws IOException {
        Engine engine = new Engine();
        hashes.add(StateCodec.hash(engine));
        try (DataDirectory data = DataDirectory.open(directory)) {
            log = data.logFile();
            try (CommandLog writer = data.recover().log()) {
                boundaries.add((int) writer.size());
                for (Command command : COMMANDS) {
                    long sequence = engine.lastSequence() + 1;
                    write(writer, sequence, command);
                    boundaries.add((int) writer.size());
                    engine.apply(sequence, 1_000 + sequence, command, event -> {});
                    hashes.add(StateCodec.hash(engine));
                }
            }
        }
        intact = Files.readAllBytes(log);
        assertEquals(intact.length, boundaries.getLast());
    }

    private static void write(CommandLog log, long sequence, Command command) throws IOException {
        LogRecords records = new LogRecords();
        records.append(sequence, 1_000 + sequence, command);
        log.append(records.bytes());
        log.sync();
    }

    @Test
    void lastRecordCutAtEveryByteIsTruncatedAndTheLogStaysUsable() throws IOException {
        int last = COMMANDS.size() - 1;
        for (int length = boundaries.get(last); length < intact.length; length++) {
            Files.write(log, Arrays.copyOf(intact, length));

            try (DataDirectory data = DataDirectory.open(directory)) {
                DataDirectory.Recovered recovered = data.recover();
                assertEquals(last, recovered.report().lastSequence());
                assertEquals(length - boundaries.get(last), recovered.report().truncatedBytes());
                assertEquals(hashes.get(last), recovered.report().hash());
                assertEquals(boundaries.get(last), (int) Files.size(log));

                // Writing the same command again must give back exactly the original file.
                write(recovered.log(), last + 1, COMMANDS.get(last));
                recovered.log().close();
            }
            assertArrayEquals(intact, Files.readAllBytes(log));
        }
    }

    @Test
    void everySingleFlippedBitInTheFileIsDetected() throws IOException {
        // Damages the file in place, one bit at a time, because recreating it for each bit is slow.
        try (FileChannel file = FileChannel.open(log, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            for (int bit = 0; bit < intact.length * 8; bit++) {
                int position = bit / 8;
                byte damaged = (byte) (intact[position] ^ 1 << bit % 8);
                file.write(ByteBuffer.wrap(new byte[] {damaged}), position);
                assertThrows(CorruptDataException.class, () -> readAll(file), "bit " + bit);
                file.write(ByteBuffer.wrap(intact, position, 1), position);
            }
            readAll(file); // and the restored file is fine again
        }
    }

    @Test
    void damagedLengthIsNotMistakenForAnUnfinishedWrite() throws IOException {
        // Makes the second record claim to run past the end of the file.
        byte[] bytes = intact.clone();
        ByteBuffer.wrap(bytes).putInt(boundaries.get(1), 100_000);
        Files.write(log, bytes);

        assertRefusesToStart("byte " + boundaries.get(1));
        assertEquals(intact.length, Files.size(log), "a refused log must be left untouched");
    }

    @Test
    void missingRecordIsDetected() throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(intact.length);
        bytes.put(intact, 0, boundaries.get(2));
        bytes.put(intact, boundaries.get(3), intact.length - boundaries.get(3));
        Files.write(log, Arrays.copyOf(bytes.array(), bytes.position()));

        assertRefusesToStart("expected sequence 3 but found 4");
    }

    @Test
    void logShorterThanItsSnapshotIsDetected() throws IOException {
        writeSnapshot(6);
        Files.write(log, Arrays.copyOf(intact, boundaries.get(4)));

        assertRefusesToStart("records are missing");
    }

    @Test
    void recoveryStartsFromTheSnapshot() throws IOException {
        writeSnapshot(4);
        assertEquals(new Start(4, 2, hashes.getLast()), recover());
    }

    @Test
    void damagedSnapshotFallsBackToAnOlderOneAndThenToTheWholeLog() throws IOException {
        writeSnapshot(2);
        writeSnapshot(4);
        damageSnapshot(4);
        assertEquals(new Start(2, 4, hashes.getLast()), recover());

        damageSnapshot(2);
        assertEquals(new Start(0, 6, hashes.getLast()), recover());
    }

    @Test
    void unfinishedSnapshotFileIsIgnored() throws IOException {
        writeSnapshot(4);
        Path whole = new SnapshotStore(directory).path(4);
        Files.write(directory.resolve("snapshot-0000000000000000006.bin.tmp"), new byte[] {1, 2, 3});
        Files.write(directory.resolve("snapshot-0000000000000000005.bin"),
                Arrays.copyOf(Files.readAllBytes(whole), 60));

        assertEquals(new Start(4, 2, hashes.getLast()), recover());
    }

    @Test
    void pruningKeepsTheSnapshotALaggingReaderNeeds() throws IOException {
        for (int sequence = 1; sequence <= 6; sequence++) {
            writeSnapshot(sequence);
        }
        SnapshotStore store = new SnapshotStore(directory);
        store.prune(3);
        assertEquals(List.of(6L, 5L, 3L), store.sequences());
    }

    @Test
    void secondProcessCannotOpenTheSameDirectory() throws IOException {
        try (DataDirectory _ = DataDirectory.open(directory)) {
            assertTrue(assertThrows(IOException.class, () -> DataDirectory.open(directory))
                    .getMessage().contains("already using"));
        }
    }

    private record Start(long snapshot, long replayed, String hash) {}

    private Start recover() throws IOException {
        try (DataDirectory data = DataDirectory.open(directory)) {
            DataDirectory.Recovered recovered = data.recover();
            recovered.log().close();
            return new Start(
                    recovered.report().snapshotSequence(), recovered.report().replayed(), recovered.report().hash());
        }
    }

    private void assertRefusesToStart(String message) throws IOException {
        try (DataDirectory data = DataDirectory.open(directory)) {
            String actual = assertThrows(CorruptDataException.class, data::recover).getMessage();
            assertTrue(actual.contains(message), actual);
        }
    }

    // The reader is not closed, because that would close the shared channel.
    @SuppressWarnings("resource")
    private static void readAll(FileChannel file) throws IOException {
        LogReader reader = LogReader.over(LogReader.source(file), LogFormat.FILE_HEADER, 0);
        while (reader.next()) {
            reader.command();
        }
        assertEquals(0, reader.incompleteBytes());
    }

    private void writeSnapshot(int sequence) throws IOException {
        Engine engine = new Engine();
        for (int i = 1; i <= sequence; i++) {
            engine.apply(i, 1_000 + i, COMMANDS.get(i - 1), event -> {});
        }
        new SnapshotStore(directory).write(sequence, boundaries.get(sequence), StateCodec.write(engine));
    }

    private void damageSnapshot(int sequence) throws IOException {
        Path file = new SnapshotStore(directory).path(sequence);
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 1;
        Files.write(file, bytes);
    }
}
