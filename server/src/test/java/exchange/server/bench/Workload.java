package exchange.server.bench;

import exchange.engine.Command;
import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.OrderType;
import exchange.engine.Side;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;

/** The same mix as the engine benchmark: half limit orders, 40% cancels, 10% market orders. */
final class Workload {
    private static final int RECENT = 4_096;
    private final SplittableRandom random = new SplittableRandom(7);
    private final List<Long> accounts;
    private final long[] orders = new long[RECENT];
    private final long[] owners = new long[RECENT];
    private int answered;

    Workload(List<Long> accounts) {
        this.accounts = accounts;
    }

    synchronized Command.Trader next() {
        long account = accounts.get(random.nextInt(accounts.size()));
        UUID key = new UUID(random.nextLong(), random.nextLong());
        int choice = random.nextInt(10);
        if (choice < 4) {
            int recent = random.nextInt(RECENT);
            return new CancelOrder(owners[recent] == 0 ? account : owners[recent], key, orders[recent]);
        }
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long quantity = 1 + random.nextInt(100);
        if (choice == 4) {
            return new PlaceOrder(account, key, 0, side, OrderType.MARKET, 0, quantity);
        }
        long away = random.nextInt(50) - 5;
        return new PlaceOrder(
                account, key, 0, side, OrderType.LIMIT, side == Side.BUY ? 14_250 - away : 14_250 + away, quantity);
    }

    /** Remembers an accepted order, so that it can be cancelled later. */
    synchronized void placed(long account, long order) {
        int slot = answered++ % RECENT;
        orders[slot] = order;
        owners[slot] = account;
    }
}
