package exchange.server.fix;

import exchange.core.ExchangeCore;
import exchange.server.ExchangeSettings;
import exchange.server.session.RateLimiter;
import exchange.server.session.Sessions;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Accepts order entry over FIX 4.4, the protocol that trading firms use, next to REST. */
@Component
public class FixGateway implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(FixGateway.class);

    private final ExchangeCore core;
    private final Sessions guests;
    private final FixFeed feed;
    private final ExchangeSettings.Fix settings;
    private final RateLimiter limiter;
    private final AtomicInteger connections = new AtomicInteger();
    private volatile ServerSocket server;

    FixGateway(ExchangeCore core, Sessions guests, FixFeed feed, ExchangeSettings settings) {
        this.core = core;
        this.guests = guests;
        this.feed = feed;
        this.settings = settings.fix();
        int perSecond = settings.guest().ordersPerSecond();
        this.limiter = new RateLimiter(perSecond * 2, perSecond, System::nanoTime);
    }

    @Override
    public void start() {
        if (settings.port() == 0) {
            return;
        }
        try {
            server = new ServerSocket(Math.max(0, settings.port()));
        } catch (IOException e) {
            throw new IllegalStateException("Could not open the FIX port " + settings.port(), e);
        }
        Thread.ofPlatform().name("fix-accept").daemon().start(this::accept);
        log.info("FIX 4.4 gateway on port {}", port());
    }

    private void accept() {
        while (isRunning()) {
            try {
                Socket socket = server.accept();
                if (connections.incrementAndGet() > settings.maxSessions()) {
                    connections.decrementAndGet();
                    socket.close();
                    continue;
                }
                FixSession session = new FixSession(socket, core, feed, new OrderEntry(core, limiter), guests::accountId);
                Thread.ofVirtual().name("fix-session").start(() -> {
                    try {
                        session.run();
                    } finally {
                        connections.decrementAndGet();
                    }
                });
            } catch (IOException e) {
                // Stopped, or this connection failed before it began.
            }
        }
    }

    public int port() {
        return server.getLocalPort();
    }

    /** Clients that are logged on. */
    public int sessions() {
        return feed.sessions().size();
    }

    @Override
    public void stop() {
        try {
            server.close();
        } catch (IOException e) {
            // It no longer accepts anything, which is all we want.
        }
        feed.sessions().forEach(FixSession::disconnect);
    }

    @Override
    public boolean isRunning() {
        return server != null && !server.isClosed();
    }
}
