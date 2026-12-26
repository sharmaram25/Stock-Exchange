package exchange.market;

import exchange.engine.Command;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.View;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * How the bots decide what to do. Two makers quote a ladder of prices around a wandering fair price and a
 * taker trades against them. This only produces commands: they go through the same path as everyone else's.
 */
public final class Strategy {
    private static final int LEVELS = 9;

    private final Random random;
    private final double[] fair = new double[Market.LISTINGS.size()];

    public Strategy(Random random) {
        this.random = random;
    }

    /** Sets the fair price to where the market already is. */
    public void startAt(int instrument, double price) {
        fair[instrument] = price;
    }

    /** A random step, plus a weak pull back to the opening price so prices stay plausible for weeks. */
    public void wander(int instrument) {
        double opening = Market.LISTINGS.get(instrument).openingPrice();
        double pull = (opening - fair[instrument]) * 0.004;
        fair[instrument] += pull + random.nextGaussian() * opening * 0.0006;
    }

    /** Moves a maker's orders to a ladder around the fair price, leaving correct ones in their queue. */
    public List<Command> quote(long maker, int instrument, int spread, List<View.OpenOrder> mine) {
        // Snapped to a fixed grid, so a small move replaces a few orders instead of all of them.
        long step = Math.max(1, Market.LISTINGS.get(instrument).openingPrice() / 4_000);
        long center = Math.round(fair[instrument] / step) * step;
        Set<Long> bids = new LinkedHashSet<>();
        Set<Long> asks = new LinkedHashSet<>();
        for (int level = 0; level < LEVELS; level++) {
            bids.add(center - step * (spread + level));
            asks.add(center + step * (spread + level));
        }
        // A patient order far away on each side. Whoever sweeps the ladder and reaches it causes a halt.
        long coarse = Math.max(1, Market.LISTINGS.get(instrument).openingPrice() / 100);
        bids.add(center * 97 / 100 / coarse * coarse);
        asks.add((center * 103 / 100 / coarse + 1) * coarse);

        List<Command> commands = new ArrayList<>();
        for (View.OpenOrder order : mine) {
            if (order.instrument() == instrument && !(order.side() == Side.BUY ? bids : asks).remove(order.price())) {
                commands.add(new Command.CancelOrder(maker, key(), order.id()));
            }
        }
        bids.forEach(price -> commands.add(limit(maker, instrument, Side.BUY, price)));
        asks.forEach(price -> commands.add(limit(maker, instrument, Side.SELL, price)));
        return commands;
    }

    /** @param middle halfway between the best bid and ask */
    public Command take(long taker, int instrument, double middle) {
        // Leans towards the fair price, so trades follow it instead of draining one side.
        double lean = Math.max(-0.3, Math.min(0.3, (fair[instrument] - middle) / fair[instrument] * 200));
        Side side = random.nextDouble() < 0.5 + lean ? Side.BUY : Side.SELL;
        long quantity = 1 + (long) Math.min(400, Math.abs(random.nextGaussian()) * 60);
        return new Command.PlaceOrder(taker, key(), instrument, side, OrderType.MARKET, 0, quantity);
    }

    private Command limit(long maker, int instrument, Side side, long price) {
        long quantity = 10 + random.nextInt(90);
        return new Command.PlaceOrder(maker, key(), instrument, side, OrderType.LIMIT, price, quantity);
    }

    private UUID key() {
        return new UUID(random.nextLong(), random.nextLong());
    }
}
