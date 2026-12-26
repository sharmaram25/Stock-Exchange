package exchange.server.metrics;

import exchange.core.BatchMeter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** What the writer thread reports. Recording a value takes no lock, so it cannot hold the writer up. */
@Component
public class WriterMetrics implements BatchMeter {
    private final Counter commands;
    private final DistributionSummary batchSize;
    private final Timer sync;
    private final Timer confirm;

    WriterMetrics(MeterRegistry registry) {
        commands = Counter.builder("exchange.commands").description("Commands made durable").register(registry);
        batchSize = DistributionSummary.builder("exchange.batch.size")
                .description("Commands sharing one fsync").register(registry);
        sync = Timer.builder("exchange.fsync").description("Writing and fsyncing one batch").register(registry);
        confirm = Timer.builder("exchange.standby.confirm")
                .description("Waiting for the standby to have a batch on its disk").register(registry);
    }

    @Override
    public void batch(int count, long syncNanos, long confirmNanos) {
        commands.increment(count);
        batchSize.record(count);
        sync.record(syncNanos, TimeUnit.NANOSECONDS);
        confirm.record(confirmNanos, TimeUnit.NANOSECONDS);
    }
}
