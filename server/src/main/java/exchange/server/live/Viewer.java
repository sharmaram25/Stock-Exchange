package exchange.server.live;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * One connected browser. Messages wait in a small outbox that a virtual thread empties, so a slow network
 * only ever blocks that thread. When the outbox fills up, everything in it is dropped and the browser is
 * sent one fresh snapshot once it has caught up.
 */
final class Viewer {
    private static final int OUTBOX = 64;

    final WebSocketSession session;
    /** The guest account this browser is signed in to, or -1. */
    final long account;
    private final BlockingQueue<TextMessage> outbox = new ArrayBlockingQueue<>(OUTBOX);
    private final Thread sender;

    // Used by the publisher thread only.
    boolean needsSnapshot = true;

    Viewer(WebSocketSession session, long account) {
        this.session = session;
        this.account = account;
        this.sender = Thread.ofVirtual().name("viewer-" + session.getId()).start(this::sendAll);
    }

    /** Never blocks. If the browser is too far behind, schedules a snapshot instead. */
    void send(TextMessage message) {
        if (!outbox.offer(message)) {
            outbox.clear();
            needsSnapshot = true;
        }
    }

    boolean hasCaughtUp() {
        return outbox.isEmpty();
    }

    /** Ends the connection from this side. */
    void leave() {
        Thread.startVirtualThread(() -> {
            try {
                session.close(CloseStatus.SERVICE_RESTARTED);
            } catch (IOException | IllegalStateException e) {
                // Gone already.
            }
        });
    }

    void close() {
        sender.interrupt();
    }

    private void sendAll() {
        try {
            while (session.isOpen()) {
                session.sendMessage(outbox.take()); // gives up after the send timeout set by the handler
            }
        } catch (InterruptedException e) {
            // Closed by the publisher.
        } catch (IOException | IllegalStateException e) {
            try {
                session.close(CloseStatus.SESSION_NOT_RELIABLE);
            } catch (IOException alreadyGone) {
                // Nothing left to do.
            }
        }
    }
}
