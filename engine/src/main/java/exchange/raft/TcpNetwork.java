package exchange.raft;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.zip.CRC32C;

/**
 * Carries messages between machines. Each machine opens one connection to each other one and only sends on
 * it. A message that cannot be delivered soon is dropped, which {@link Raft} is made for.
 *
 * <p>Nothing here is encrypted, and any machine that can reach the port is believed. It belongs on a
 * private network.
 *
 * <pre>connection = magic (4) | version (4) | sender (4) | frame*
 * frame = length (4) | CRC32C (4) | message</pre>
 */
public final class TcpNetwork implements Raft.Network, Closeable {
    /** Takes a message in, and may wait, which slows the sender down. */
    public interface Inbox {
        void accept(Message message) throws InterruptedException;
    }

    private static final int MAGIC = 0x52504C4E; // "RPLN"
    private static final int VERSION = 1;
    private static final int LARGEST_FRAME = 1 << 24;
    private static final int QUEUE = 512;
    private static final int CONNECT_MILLIS = 1_000;
    private static final int RETRY_MILLIS = 100;

    private final int self;
    private final Inbox inbox;
    private final ServerSocket server;
    private final Map<Integer, ArrayBlockingQueue<Message>> outboxes = new HashMap<>();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** @param others looked up again for each connection, because a restarted machine may have a new address */
    public TcpNetwork(int self, int port, Map<Integer, Supplier<InetSocketAddress>> others, Inbox inbox)
            throws IOException {
        this.self = self;
        this.inbox = inbox;
        this.server = new ServerSocket(port);
        others.forEach((id, address) -> {
            outboxes.put(id, new ArrayBlockingQueue<>(QUEUE));
            Thread.ofPlatform().name("peer-" + id + "-send").daemon().start(() -> deliver(id, address));
        });
        Thread.ofPlatform().name("peer-accept").daemon().start(this::accept);
    }

    @Override
    public void send(int to, Message message) {
        outboxes.get(to).offer(message);
    }

    private void deliver(int id, Supplier<InetSocketAddress> address) {
        ArrayBlockingQueue<Message> outbox = outboxes.get(id);
        while (!closed) {
            try (Socket socket = new Socket()) {
                sockets.add(socket);
                socket.connect(address.get(), CONNECT_MILLIS);
                socket.setTcpNoDelay(true);
                var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 1 << 16));
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeInt(self);
                outbox.clear(); // old news, and the newest heartbeat says it all
                out.flush();
                while (!closed) {
                    Message message = outbox.take();
                    do {
                        byte[] bytes = Message.encode(message);
                        out.writeInt(bytes.length);
                        out.writeInt(crc(bytes));
                        out.write(bytes);
                    } while ((message = outbox.poll()) != null);
                    out.flush();
                }
            } catch (IOException e) {
                sleep();
            } catch (InterruptedException e) {
                return;
            } finally {
                sockets.removeIf(Socket::isClosed);
            }
        }
    }

    private void accept() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                sockets.add(socket);
                Thread.ofPlatform().name("peer-receive").daemon().start(() -> receive(socket));
            } catch (IOException e) {
                // Closed, or one connection failed before it began.
            }
        }
    }

    private void receive(Socket socket) {
        try (socket; var in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) {
                return;
            }
            int from = in.readInt();
            if (!outboxes.containsKey(from)) {
                return;
            }
            while (!closed) {
                int length = in.readInt();
                int crc = in.readInt();
                if (length < 0 || length > LARGEST_FRAME) {
                    return;
                }
                byte[] bytes = in.readNBytes(length);
                if (bytes.length < length || crc(bytes) != crc) {
                    return;
                }
                Message message = Message.decode(bytes);
                if (message.from() != from) {
                    return;
                }
                inbox.accept(message);
            }
        } catch (IOException e) {
            // The sender will connect again.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            sockets.remove(socket);
        }
    }

    private static int crc(byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    private static void sleep() {
        try {
            Thread.sleep(RETRY_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        server.close();
        for (Socket socket : sockets) {
            socket.close();
        }
        outboxes.values().forEach(outbox -> outbox.offer(new Message.GiveVote(self, 0, true, false))); // wakes it up
    }
}
