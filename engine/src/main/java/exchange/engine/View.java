package exchange.engine;

import java.util.ArrayList;
import java.util.List;

/** Immutable copies of engine state that are safe to hand to other threads. */
public final class View {
    private View() {}

    /**
     * @param lastPrice      price of the latest trade, or 0 before the first
     * @param referencePrice what price moves are measured against
     * @param auctionEnds    when a halted instrument may reopen, or 0 when it trades normally
     */
    public record Instrument(
            int id, String symbol, String name, long lastPrice, long referencePrice, long auctionEnds) {}

    public record Level(long price, long quantity, int orders) {}

    public record Holding(long available, long reserved) {}

    public record OpenOrder(
            long id, long account, int instrument, Side side, long price, long quantity, long remaining) {}

    public record Account(
            long id,
            AccountKind kind,
            String name,
            long openedAt,
            long cash,
            long reservedCash,
            List<Holding> holdings,
            List<OpenOrder> openOrders) {}

    static OpenOrder of(Order order) {
        return new OpenOrder(
                order.id, order.account.id, order.instrument, order.side, order.price, order.quantity, order.remaining);
    }

    static Account of(exchange.engine.Account account, int instruments) {
        List<Holding> holdings = new ArrayList<>();
        for (int i = 0; i < instruments; i++) {
            holdings.add(new Holding(account.shares(i), account.reservedShares(i)));
        }
        return new Account(
                account.id, account.kind, account.name, account.openedAt, account.cash, account.reservedCash,
                List.copyOf(holdings), account.openOrders.values().stream().map(View::of).toList());
    }
}
