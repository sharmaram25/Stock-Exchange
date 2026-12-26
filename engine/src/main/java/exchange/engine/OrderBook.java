package exchange.engine;

import java.util.Comparator;
import java.util.TreeMap;

/** Resting orders for one instrument. Both sides are sorted best price first. */
final class OrderBook {
    private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();

    TreeMap<Long, PriceLevel> side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    PriceLevel best(Side side) {
        var best = side(side).firstEntry();
        return best == null ? null : best.getValue();
    }

    PriceLevel add(Order order) {
        PriceLevel level = side(order.side).computeIfAbsent(order.price, PriceLevel::new);
        level.append(order);
        return level;
    }

    /** Removes the order, and its level if that leaves the level empty. */
    PriceLevel remove(Order order) {
        PriceLevel level = order.level;
        level.remove(order);
        if (level.isEmpty()) {
            side(order.side).remove(level.price);
        }
        return level;
    }

    /** Would a taker on {@code side} with this limit trade against {@code level}? */
    static boolean crosses(Side side, long limit, PriceLevel level) {
        return side == Side.BUY ? level.price <= limit : level.price >= limit;
    }
}
