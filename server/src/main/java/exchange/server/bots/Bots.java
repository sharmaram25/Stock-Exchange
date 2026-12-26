package exchange.server.bots;

import exchange.core.ExchangeCore;
import exchange.core.ExchangeUnavailableException;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.View;
import exchange.server.ExchangeSettings;
import exchange.server.Market;
import exchange.server.live.Publisher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Keeps the market alive. Two makers quote a ladder of prices around a wandering fair price and a taker
 * trades against them. They send ordinary commands through the same queue as everyone else. When nobody
 * is watching they slow down, because every command stays in the log for good.
 */
@Component
class Bots implements SmartLifecycle {
    private static final int LEVELS = 9;
    private static final long ACTIVE_PAUSE_MILLIS = 350;
    private static final long IDLE_PAUSE_MILLIS = 10_000;

    private final ExchangeCore core;
    private final Publisher publisher;
    private final boolean enabled;
    private final Random random = new Random();
    private final double[] fair = new double[Market.LISTINGS.size()];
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
            List<Long> ids = core.query(engine -> engine.accounts().stream()
                    .filter(account -> account.kind() == AccountKind.BOT).map(View.Account::id).toList()).join();
            for (int i = 0; i < fair.length; i++) {
                fair[i] = middle(i);
                quote(ids.get(0), i, 1);
                quote(ids.get(1), i, 2);
            }
            while (running) {
                try {
                    int instrument = random.nextInt(fair.length);
                    wander(instrument);
                    quote(ids.get(random.nextInt(2)), instrument, 1 + random.nextInt(2));
                    take(ids.get(2), random.nextInt(fair.length));
                } catch (ExchangeUnavailableException | CompletionException e) {
                    // Busy or stopping. Bots give way to people.
                }
                sleepWhileIdle();
            }
        } catch (InterruptedException | ExchangeUnavailableException | CompletionException e) {
            // Shutting down.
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

    /** A random step, plus a weak pull back to the opening price so prices stay plausible for weeks. */
    private void wander(int instrument) {
        double opening = Market.LISTINGS.get(instrument).openingPrice();
        double pull = (opening - fair[instrument]) * 0.004;
        fair[instrument] += pull + random.nextGaussian() * opening * 0.0006;
    }

    /** Moves this maker's orders to a ladder around the fair price, leaving correct ones in their queue. */
    private void quote(long maker, int instrument, int spread) {
        // Snapped to a fixed grid, so a small move replaces a few orders instead of all of them.
        long step = Math.max(1, Market.LISTINGS.get(instrument).openingPrice() / 4_000);
        long center = Math.round(fair[instrument] / step) * step;
        Set<Long> bids = new HashSet<>();
        Set<Long> asks = new HashSet<>();
        for (int level = 0; level < LEVELS; level++) {
            bids.add(center - step * (spread + level));
            asks.add(center + step * (spread + level));
        }

        List<View.OpenOrder> mine = core.query(engine -> engine.account(maker).openOrders()).join();
        List<Command> cancels = new ArrayList<>();
        for (View.OpenOrder order : mine) {
            if (order.instrument() == instrument
                    && !(order.side() == Side.BUY ? bids : asks).remove(order.price())) {
                cancels.add(new Command.CancelOrder(maker, key(), order.id()));
            }
        }
        cancels.forEach(core::submit);
        bids.forEach(price -> place(maker, instrument, Side.BUY, price));
        asks.forEach(price -> place(maker, instrument, Side.SELL, price));
    }

    private void place(long maker, int instrument, Side side, long price) {
        long quantity = 20 + random.nextInt(180);
        core.submit(new Command.PlaceOrder(maker, key(), instrument, side, OrderType.LIMIT, price, quantity));
    }

    private void take(long taker, int instrument) {
        // Leans towards the fair price, so trades follow it instead of draining one side.
        double lean = Math.clamp((fair[instrument] - middle(instrument)) / fair[instrument] * 200, -0.3, 0.3);
        Side side = random.nextDouble() < 0.5 + lean ? Side.BUY : Side.SELL;
        long quantity = 1 + (long) Math.min(400, Math.abs(random.nextGaussian()) * 60);
        core.submit(new Command.PlaceOrder(taker, key(), instrument, side, OrderType.MARKET, 0, quantity));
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

    private UUID key() {
        return new UUID(random.nextLong(), random.nextLong());
    }
}
