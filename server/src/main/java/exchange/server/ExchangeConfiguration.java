package exchange.server;

import exchange.core.ExchangeCore;
import exchange.engine.Engine;
import exchange.market.Market;
import exchange.server.live.Publisher;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class ExchangeConfiguration {
    private static final Logger log = LoggerFactory.getLogger(ExchangeConfiguration.class);

    @Bean(destroyMethod = "close")
    ExchangeCore exchangeCore(ExchangeSettings settings, Publisher publisher) throws IOException {
        var defaults = ExchangeCore.Config.defaults(settings.dataDirectory());
        ExchangeCore core = ExchangeCore.start(
                new ExchangeCore.Config(
                        defaults.directory(), settings.queueCapacity(), defaults.maxBatch(), settings.snapshotEvery(),
                        defaults.minFreeBytes(), defaults.clock(), defaults.onFatal()),
                publisher);
        var recovery = core.recovery();
        log.info("Recovered to sequence {} in {} ms: snapshot {}, {} commands replayed, {} bytes truncated, state {}",
                recovery.lastSequence(), Math.round(recovery.millis()), recovery.snapshotSequence(),
                recovery.replayed(), recovery.truncatedBytes(), recovery.hash());
        Market.opening(core.query(Engine::instruments).join(), core.query(Engine::accounts).join())
                .forEach(command -> core.submit(command).join());
        publisher.start(core);
        return core;
    }
}
