package exchange.server;

import exchange.core.ExchangeCore;
import exchange.core.ExchangeUnavailableException;
import exchange.engine.Command;
import exchange.market.Market;
import exchange.server.fix.FixFeed;
import exchange.server.live.Publisher;
import exchange.server.metrics.WriterMetrics;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ExchangeConfiguration {
    private static final Logger log = LoggerFactory.getLogger(ExchangeConfiguration.class);

    @Bean(destroyMethod = "close")
    ExchangeCore exchangeCore(ExchangeSettings settings, Publisher publisher, FixFeed fix, WriterMetrics metrics)
            throws IOException {
        var defaults = ExchangeCore.Config.defaults(settings.dataDirectory());
        ExchangeCore core = ExchangeCore.start(
                new ExchangeCore.Config(
                        defaults.directory(), settings.queueCapacity(), defaults.maxBatch(), settings.snapshotEvery(),
                        defaults.minFreeBytes(), defaults.clock(), defaults.onFatal()),
                (sequence, time, events) -> {
                    publisher.accept(sequence, time, events);
                    fix.accept(sequence, time, events);
                },
                cluster(settings),
                metrics);
        var recovery = core.recovery();
        log.info("Recovered to sequence {} in {} ms: snapshot {}, {} commands replayed, {} bytes truncated, state {}",
                recovery.lastSequence(), Math.round(recovery.millis()), recovery.snapshotSequence(),
                recovery.replayed(), recovery.truncatedBytes(), recovery.hash());
        openMarket(core);
        publisher.start(core);
        return core;
    }

    /** Null when this machine runs alone. */
    private static ExchangeCore.Cluster cluster(ExchangeSettings settings) {
        int self = settings.cluster().self();
        if (self == 0) {
            return null;
        }
        if (settings.sessionKey() == null || settings.sessionKey().length() < 32) {
            throw new IllegalStateException("The machines of a cluster need the same SESSION_KEY, of 32 characters or more");
        }
        Map<Integer, String> addresses = settings.cluster().addresses();
        int port = address(addresses.remove(self)).getPort();
        Map<Integer, Supplier<InetSocketAddress>> others = new HashMap<>();
        addresses.forEach((id, address) -> others.put(id, () -> address(address)));
        return new ExchangeCore.Cluster(self, port, others, settings.cluster().electionMillis());
    }

    private static InetSocketAddress address(String text) {
        int colon = text.lastIndexOf(':');
        return new InetSocketAddress(text.substring(0, colon), Integer.parseInt(text.substring(colon + 1)));
    }

    /**
     * Returns once the market is open on this machine. In a cluster, whichever machine leads opens it, and
     * the others see that happen in their logs.
     */
    private static void openMarket(ExchangeCore core) {
        boolean waiting = false;
        while (true) {
            List<Command> missing = core.query(engine ->
                    Market.opening(engine.instruments(), engine.accounts())).join();
            if (missing.isEmpty()) {
                return;
            }
            try {
                if (core.leads()) {
                    core.submit(missing.getFirst()).join();
                    continue;
                }
                if (!waiting) {
                    log.info("Waiting for a majority of the cluster");
                    waiting = true;
                }
                Thread.sleep(50);
            } catch (ExchangeUnavailableException | CompletionException e) {
                // No longer the leader. Look again at what is missing.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Stopped before the market opened", e);
            }
        }
    }
}
