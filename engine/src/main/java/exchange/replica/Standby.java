package exchange.replica;

import exchange.engine.Engine;
import exchange.engine.StateCodec;
import exchange.log.CommandLog;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

/**
 * Keeps a second copy of a primary's log on this machine, and an engine that has already applied it. When
 * promoted it leaves a normal data directory behind, which an exchange then starts from.
 */
public final class Standby implements Closeable {
    private static final long RETRY_MILLIS = 200;

    /** The primary has a different history, so this copy must not follow it. */
    public static final class DivergedException extends IOException {
        private static final long serialVersionUID = 1;

        DivergedException(long sequence) {
            super("This log, which ends at command " + sequence + ", is not part of the primary's. Commands may exist"
                    + " only here. Keep it if they matter, and start the standby again with an empty directory.");
        }
    }

    private final DataDirectory data;
    private final CommandLog log;
    private final Engine engine;
    private final LogReader reader;
    private volatile long sequence;
    private volatile boolean complete;
    private volatile long lastContact = System.nanoTime();

    public Standby(Path directory) throws IOException {
        data = DataDirectory.open(directory);
        try {
            DataDirectory.Recovered recovered = data.recover();
            log = recovered.log();
            engine = recovered.engine();
            sequence = engine.lastSequence();
            reader = LogReader.openAt(data.logFile(), log.durableOffset(), sequence);
        } catch (IOException | RuntimeException e) {
            data.close();
            throw e;
        }
    }

    /** The last command on this disk. */
    public long sequence() {
        return sequence;
    }

    /**
     * Whether this copy had everything the primary had when they last spoke. Until then it may lack commands
     * that were answered long ago, so it must not be promoted. If the primary requires a standby, this
     * stays true for good: it cannot answer anything more without this copy.
     */
    public boolean complete() {
        return complete;
    }

    /**
     * Follows the primary, reconnecting as needed.
     *
     * @param primary looked up for every attempt, because a restarted machine may have a new address
     * @param promote asked regularly, with the milliseconds since the primary was last heard; true ends this
     */
    public void follow(Supplier<InetSocketAddress> primary, LongPredicate promote) throws IOException {
        BooleanSupplier done = () -> promote.test((System.nanoTime() - lastContact) / 1_000_000);
        while (!done.getAsBoolean()) {
            try (Socket socket = new Socket()) {
                socket.connect(primary.get(), (int) RETRY_MILLIS * 5);
                socket.setTcpNoDelay(true);
                socket.setSoTimeout((int) RETRY_MILLIS);
                receive(socket, done);
            } catch (DivergedException e) {
                throw e;
            } catch (IOException e) {
                pause();
            }
        }
    }

    private void receive(Socket socket, BooleanSupplier done) throws IOException {
        DataInputStream in = new DataInputStream(new PatientInput(socket.getInputStream(), done));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        ByteBuffer hello = ByteBuffer.allocate(20).putInt(Replicator.MAGIC).putInt(LogReader.VERSION)
                .putLong(log.durableOffset());
        try (var source = data.openLog()) {
            hello.putInt(Checksum.of(source, log.durableOffset()));
        }
        out.write(hello.array());
        out.flush();
        if (in.readByte() != 1) {
            throw new DivergedException(sequence);
        }

        byte[] chunk = new byte[Replicator.CHUNK];
        while (true) {
            long primaryEnd = in.readLong();
            int length = in.readInt();
            lastContact = System.nanoTime();
            complete = log.durableOffset() >= primaryEnd;
            if (length == 0) {
                continue;
            }
            in.readFully(chunk, 0, length);
            log.copy(ByteBuffer.wrap(chunk, 0, length));
            apply(); // also verifies every record, so a confirmation means a readable copy
            complete = log.durableOffset() >= primaryEnd;
            out.writeLong(log.durableOffset());
            out.flush();
        }
    }

    private void apply() throws IOException {
        reader.limit(log.durableOffset());
        while (reader.next()) {
            engine.apply(reader.sequence(), reader.timestamp(), reader.command(), event -> {});
            sequence = reader.sequence();
        }
    }

    private void pause() {
        try {
            Thread.sleep(RETRY_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops following. The engine's state is saved as a snapshot, so starting from here is quick. */
    @Override
    public void close() throws IOException {
        try (data; log; reader) {
            if (sequence > 0) {
                data.snapshots().write(sequence, reader.offset(), StateCodec.write(engine));
            }
        }
    }

    /** Waits through read timeouts, so that a quiet connection can still be asked whether to stop. */
    private static final class PatientInput extends java.io.FilterInputStream {
        private final BooleanSupplier done;
        private long silentSince = System.nanoTime();

        PatientInput(java.io.InputStream in, BooleanSupplier done) {
            super(in);
            this.done = done;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] into, int from, int length) throws IOException {
            while (true) {
                if (done.getAsBoolean()) {
                    throw new IOException("Promoted");
                }
                try {
                    int read = in.read(into, from, length);
                    silentSince = System.nanoTime();
                    return read;
                } catch (java.net.SocketTimeoutException e) {
                    if ((System.nanoTime() - silentSince) / 1_000_000 > Replicator.SILENCE_LIMIT_MILLIS) {
                        throw e;
                    }
                }
            }
        }
    }
}
