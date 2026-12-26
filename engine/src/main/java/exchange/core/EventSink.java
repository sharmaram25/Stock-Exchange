package exchange.core;

import exchange.engine.Event;
import java.util.List;

/** Receives the events of each command once it is durable. Runs on the writer thread, so it must not block. */
@FunctionalInterface
public interface EventSink {
    void accept(long sequence, long timestamp, List<Event> events);
}
