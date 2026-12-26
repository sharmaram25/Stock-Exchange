package exchange.server.metrics;

import exchange.core.ClusterStatus;
import exchange.core.ExchangeCore;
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
        gauge(registry, "exchange.leads", "1 on the machine that accepts commands", () -> core.leads() ? 1 : 0);
        gauge(registry, "exchange.cluster.term", "Goes up with every election",
                () -> core.cluster() == null ? 0 : core.cluster().term());
        gauge(registry, "exchange.cluster.reachable", "Other machines the leader hears from",
                () -> core.cluster() == null ? 0
                        : core.cluster().others().stream().filter(ClusterStatus.Other::reachable).count());
        gauge(registry, "exchange.cluster.behind", "Bytes of the log that the slowest reachable machine lacks",
                () -> core.cluster() == null ? 0 : core.cluster().others().stream()
                        .filter(ClusterStatus.Other::reachable).mapToLong(ClusterStatus.Other::behind).max().orElse(0));
        gauge(registry, "exchange.recovery.duration", "Milliseconds the last recovery took",
                () -> core.recovery().millis());
    }

    private static void gauge(MeterRegistry registry, String name, String about, Supplier<Number> value) {
        Gauge.builder(name, value).description(about).register(registry);
    }
}
