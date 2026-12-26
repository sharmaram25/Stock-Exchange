package exchange.server;

import exchange.core.ExchangeCore;
import exchange.engine.Engine;
import exchange.market.Market;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Ends halts once their auction time is over. The engine has no clock of its own, so somebody has to ask;
 * it still checks the time itself, against the timestamp in the log.
 */
@Component
class Reopener {
    private final ExchangeCore core;

    Reopener(ExchangeCore core) {
        this.core = core;
    }

    @Scheduled(fixedDelay = 250)
    void reopen() {
        if (!core.leads()) {
            return;
        }
        try {
            Market.dueToReopen(core.query(Engine::instruments).join(), System.currentTimeMillis())
                    .forEach(core::submit);
        } catch (RuntimeException e) {
            // Busy or stopping. The next run tries again.
        }
    }
}
