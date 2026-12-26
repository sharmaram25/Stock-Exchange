package exchange.server.bots;

import exchange.core.ExchangeCore;
import exchange.core.ExchangeUnavailableException;
import exchange.engine.Side;
import exchange.engine.View;
import exchange.server.ExchangeSettings;
import exchange.market.Market;
import exchange.market.Strategy;
import exchange.server.live.Publisher;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletionException;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Keeps the market alive by running the {@link Strategy}. Bots send ordinary commands through the same queue as everyone else. When nobody
 * is watching they slow down, because every command stays in the log for good.
 */
@Component
class Bots implements SmartLifecycle {
    private static final long ACTIVE_PAUSE_MILLIS = 350;
    private static final long IDLE_PAUSE_MILLIS = 10_000;

    private final ExchangeCore core;
    private final Publisher publisher;
    private final boolean enabled;
    private final Random random = new Random();
    private final Strategy strategy = new Strategy(random);
    private volatile boolean running;
    private Thread thread;

    Bots(ExchangeCore core, Publisher publisher, ExchangeSettings settings) {
        this.core = core;
        this.publisher = publisher;
        this.enabled = settings.botsEnabled();
    }

    @Override
    public void start() {
        running = true;
        if (enabled) {
            thread = Thread.ofVirtual().name("bots").start(this::run);
        }
    }

    @Override
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void run() {
        try {
            while (running) {
                try {
                    if (core.leads()) {
                        trade();
                    }
                } catch (ExchangeUnavailableException | CompletionException e) {
                    // Busy, stopping, or no longer the leader. Bots give way to people.
                }
                Thread.sleep(ACTIVE_PAUSE_MILLIS);
            }
        } catch (InterruptedException e) {
            // Shutting down.
        }
    }

    /** Trades for as long as this machine leads. */
    private void trade() throws InterruptedException {
        List<Long> ids = core.query(engine -> Market.botIds(engine.accounts())).join();
        int instruments = Market.LISTINGS.size();
        for (int i = 0; i < instruments; i++) {
            strategy.startAt(i, middle(i));
            quote(ids.get(0), i, 1);
            quote(ids.get(1), i, 2);
        }
        while (running && core.leads()) {
            int instrument = random.nextInt(instruments);
            strategy.wander(instrument);
            quote(ids.get(random.nextInt(2)), instrument, 1 + random.nextInt(2));
            take(ids.get(2), random.nextInt(instruments));
            sleepWhileIdle();
        }
    }

    /** Pauses between rounds, but notices quickly when the first visitor arrives. */
    private void sleepWhileIdle() throws InterruptedException {
        long pause = ACTIVE_PAUSE_MILLIS / 2 + random.nextLong(ACTIVE_PAUSE_MILLIS);
        long idleUntil = System.currentTimeMillis() + IDLE_PAUSE_MILLIS;
        do {
            Thread.sleep(pause);
        } while (publisher.viewers() == 0 && System.currentTimeMillis() < idleUntil);
    }

    private void quote(long maker, int instrument, int spread) {
        List<View.OpenOrder> mine = core.query(engine -> engine.account(maker).openOrders()).join();
        strategy.quote(maker, instrument, spread, mine).forEach(core::submit);
    }

    private void take(long taker, int instrument) {
        core.submit(strategy.take(taker, instrument, middle(instrument)));
    }

    private double middle(int instrument) {
        return core.query(engine -> {
            var bids = engine.depth(instrument, Side.BUY);
            var asks = engine.depth(instrument, Side.SELL);
            return bids.isEmpty() || asks.isEmpty()
                    ? (double) publisher.lastPrice(instrument)
                    : (bids.getFirst().price() + asks.getFirst().price()) / 2.0;
        }).join();
    }
}
