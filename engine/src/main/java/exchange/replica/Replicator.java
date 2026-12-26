package exchange.replica;

import exchange.log.LogReader;
import exchange.log.LogSource;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The primary's side of replication. Sends the log, byte for byte, to one standby, and holds back answers
 * until the standby has the commands on its own disk.
 *
 * <pre>
 * standby: magic (4) | log version (4) | its log size (8) | CRC of its whole log (4)
 * primary: 1 if that is a prefix of the primary's log, else 0 and goodbye
 * primary: (end of the primary's log (8) | length (4) | log bytes)*, where length 0 only says "still here"
 * standby: (log size now on disk (8))*
 * </pre>
 */
public final class Replicator implements Closeable {
    static final int MAGIC = 0x52504C52; // "RPLR"
    static final int CHUNK = 1 << 18;
    static final int HEARTBEAT_MILLIS = 500;
    static final int SILENCE_LIMIT_MILLIS = 3_000;
    private static final long PATIENCE_MILLIS = 1_000;

    public enum State {
        /** Nobody is connected: this machine has the only copy. */
        ALONE,
        /** A standby is receiving what it missed. Answers do not wait for it yet. */
        CATCHING_UP,
        /** Every answered command is on both disks. */
        IN_SYNC
    }

    private final Path logFile;
    private final boolean required;
    private final ServerSocket server;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition moreLogged = lock.newCondition();
    private final Condition confirmation = lock.newCondition();

    // Guarded by lock.
    private Socket standby;
    private long logged;
    private long confirmed;
    private State state = State.ALONE;
    private boolean closed;

    /**
     * @param logged   how much of the log is already safely on this disk
     * @param required if true, nothing is answered unless a standby confirmed it, so the exchange stops
     *                 when there is none; if false, it carries on alone
     */
    public static Replicator listen(int port, Path logFile, long logged, boolean required) throws IOException {
        return new Replicator(new ServerSocket(port), logFile, logged, required);
    }

    private Replicator(ServerSocket server, Path logFile, long logged, boolean required) {
        this.server = server;
        this.logged = logged;
        this.logFile = logFile;
        this.required = required;
        Thread.ofPlatform().name("replica-accept").daemon().start(this::accept);
    }

    public int port() {
        return server.getLocalPort();
    }

    public State state() {
        lock.lock();
        try {
            return state;
        } finally {
            lock.unlock();
        }
    }

    /** Tells the standby how much of the log is safely on this disk, without waiting. */
    public void logged(long offset) {
        lock.lock();
        try {
            logged = offset;
            moreLogged.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until the standby has everything up to {@code offset} on its disk. If it does not answer in
     * time it is disconnected, and has to catch up before it counts again.
     *
     * @throws IOException if this was closed while a required confirmation was still missing
     */
    public void awaitConfirmed(long offset) throws IOException {
        lock.lock();
        try {
            long patience = TimeUnit.MILLISECONDS.toNanos(PATIENCE_MILLIS);
            while (confirmed < offset || state != State.IN_SYNC) {
                if (closed) {
                    throw new IOException("Stopped before a standby confirmed");
                }
                if (!required && state != State.IN_SYNC) {
                    return;
                }
                if (required && state != State.IN_SYNC) {
                    confirmation.awaitNanos(TimeUnit.MILLISECONDS.toNanos(PATIENCE_MILLIS));
                } else if (patience <= 0) {
                    drop(standby);
                } else {
                    patience = confirmation.awaitNanos(patience);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the standby", e);
        } finally {
            lock.unlock();
        }
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                Thread.ofPlatform().name("replica-send").daemon().start(() -> serve(socket));
            } catch (IOException e) {
                // Closed, or one connection failed before it began.
            }
        }
    }

    private void serve(Socket socket) {
        try (socket; FileChannel log = FileChannel.open(logFile, StandardOpenOption.READ)) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(SILENCE_LIMIT_MILLIS);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            if (in.readInt() != MAGIC || in.readInt() != LogReader.VERSION) {
                return;
            }
            long offset = in.readLong();
            int crc = in.readInt();
            boolean known = offset <= loggedNow() && Checksum.of(LogReader.source(log), offset) == crc;
            out.writeByte(known ? 1 : 0);
            out.flush();
            if (!known || !attach(socket, offset)) {
                return;
            }
            socket.setSoTimeout(0); // confirmations come only when there is something to confirm
            Thread.ofPlatform().name("replica-confirm").daemon().start(() -> readConfirmations(socket, in));
            send(LogReader.source(log), socket, out, offset);
        } catch (IOException | InterruptedException e) {
            // The standby will connect again.
        } finally {
            detach(socket);
        }
    }

    private void send(LogSource log, Socket socket, DataOutputStream out, long offset)
            throws IOException, InterruptedException {
        ByteBuffer chunk = ByteBuffer.allocate(CHUNK);
        while (!socket.isClosed()) {
            long end = waitForMore(offset);
            chunk.clear().limit((int) Math.min(CHUNK, end - offset));
            while (chunk.hasRemaining()) {
                offset += log.read(chunk, offset);
            }
            out.writeLong(end);
            out.writeInt(chunk.position());
            out.write(chunk.array(), 0, chunk.position());
            out.flush();
        }
    }

    /** Returns the durable end of the log: beyond {@code offset}, or equal to it when a heartbeat is due. */
    private long waitForMore(long offset) throws InterruptedException {
        lock.lock();
        try {
            if (logged <= offset) {
                moreLogged.await(HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS);
            }
            return Math.max(logged, offset);
        } finally {
            lock.unlock();
        }
    }

    private void readConfirmations(Socket socket, DataInputStream in) {
        try {
            while (true) {
                long offset = in.readLong();
                lock.lock();
                try {
                    if (standby != socket) {
                        return;
                    }
                    confirmed = offset;
                    if (confirmed >= logged) {
                        state = State.IN_SYNC;
                    }
                    confirmation.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        } catch (IOException e) {
            detach(socket);
        }
    }

    private long loggedNow() {
        lock.lock();
        try {
            return logged;
        } finally {
            lock.unlock();
        }
    }

    /** The newest connection wins: an older one from the same standby may not have noticed it is dead. */
    private boolean attach(Socket socket, long offset) {
        lock.lock();
        try {
            if (closed) {
                return false;
            }
            drop(standby);
            standby = socket;
            confirmed = offset;
            state = confirmed >= logged ? State.IN_SYNC : State.CATCHING_UP;
            confirmation.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void detach(Socket socket) {
        lock.lock();
        try {
            if (standby == socket) {
                drop(socket);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Call with the lock held. */
    private void drop(Socket socket) {
        if (socket == null) {
            return;
        }
        standby = null;
        state = State.ALONE;
        confirmation.signalAll();
        try {
            socket.close();
        } catch (IOException e) {
            // Gone either way.
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
        lock.lock();
        try {
            closed = true;
            drop(standby);
            moreLogged.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
