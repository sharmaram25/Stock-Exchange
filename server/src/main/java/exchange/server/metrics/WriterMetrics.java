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
    private final Timer answer;

    WriterMetrics(MeterRegistry registry) {
        commands = Counter.builder("exchange.commands").description("Commands accepted here and made durable").register(registry);
        batchSize = DistributionSummary.builder("exchange.batch.size")
                .description("Commands sharing one fsync").register(registry);
        sync = Timer.builder("exchange.fsync").description("Writing and fsyncing one batch").register(registry);
        answer = Timer.builder("exchange.answer")
                .description("From logging a batch to its first answer; in a cluster this includes the other machines").register(registry);
    }

    @Override
    public void synced(int count, long nanos) {
        commands.increment(count);
        batchSize.record(count);
        sync.record(nanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void answered(long nanos) {
        answer.record(nanos, TimeUnit.NANOSECONDS);
    }
}
