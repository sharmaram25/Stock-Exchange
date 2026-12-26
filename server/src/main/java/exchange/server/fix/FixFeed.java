package exchange.server.fix;

import exchange.core.EventSink;
import exchange.engine.Event;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Hands engine events to the FIX sessions. Called by the writer thread, so it never waits for a client. */
@Component
public class FixFeed implements EventSink {
    private final Set<FixSession> sessions = ConcurrentHashMap.newKeySet();

    @Override
    public void accept(long sequence, long timestamp, List<Event> events) {
        for (FixSession session : sessions) {
            session.offer(sequence, timestamp, events);
        }
    }

    Set<FixSession> sessions() {
        return sessions;
    }
}
