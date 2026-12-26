package exchange.server.metrics;

import exchange.core.ExchangeCore;
import exchange.replica.Replicator;
import exchange.server.fix.FixGateway;
import exchange.server.history.Projector;
import exchange.server.live.Publisher;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Values that are read when someone asks. None of them needs the writer thread. */
@Component
class ExchangeGauges {
    ExchangeGauges(MeterRegistry registry, ExchangeCore core, Projector projector, Publisher publisher, FixGateway fix) {
        gauge(registry, "exchange.queue.depth", "Commands waiting for the writer", core::queued);
        gauge(registry, "exchange.projector.lag", "Commands not yet in PostgreSQL",
                () -> core.durable().sequence() - Math.max(0, projector.projectedSequence()));
        gauge(registry, "exchange.log.size", "Bytes in the command log", () -> core.durable().offset());
        gauge(registry, "exchange.viewers", "Browsers watching", publisher::viewers);
        gauge(registry, "exchange.fix.sessions", "Logged-on FIX clients", fix::sessions);
        gauge(registry, "exchange.standby.in.sync", "1 when every answered command is on two disks",
                () -> core.replicator() != null && core.replicator().state() == Replicator.State.IN_SYNC ? 1 : 0);
        gauge(registry, "exchange.recovery.duration", "Milliseconds the last recovery took",
                () -> core.recovery().millis());
    }

    private static void gauge(MeterRegistry registry, String name, String about, Supplier<Number> value) {
        Gauge.builder(name, value).description(about).register(registry);
    }
}
