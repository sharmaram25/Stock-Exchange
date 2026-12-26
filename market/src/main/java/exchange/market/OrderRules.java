package exchange.market;

import exchange.engine.Reason;

/** What people are told about their orders, the same in every edition. */
public final class OrderRules {
    private OrderRules() {}

    /**
     * Whether a limit price is close enough to the opening price. Never relative to the last trade, because
     * a retry must not be judged differently from the first attempt.
     */
    public static boolean allowsPrice(int instrument, long price) {
        return price >= lowest(instrument) && price <= highest(instrument);
    }

    public static String priceRange(int instrument) {
        return "The price must be between " + money(lowest(instrument)) + " and " + money(highest(instrument)) + ".";
    }

    public static String explain(Reason reason) {
        return switch (reason) {
            case INVALID_QUANTITY -> "Quantity must be at least 1.";
            case INVALID_PRICE -> "A limit order needs a price above zero, and a market order must not have one.";
            case OVERFLOW -> "This order is too large.";
            case INSUFFICIENT_CASH -> "You do not have enough available cash.";
            case INSUFFICIENT_SHARES -> "You do not have enough available shares. Short selling is not allowed.";
            case UNKNOWN_ORDER -> "This order is no longer open.";
            case KEY_REUSED -> "This idempotency key was already used for a different request.";
            case COMMAND_LIMIT -> "This guest session has used all its orders. Start a new one to keep trading.";
            case HALTED -> "Trading is paused, so there is no market price. A limit order can join the auction.";
            default -> "The order was rejected.";
        };
    }

    private static long lowest(int instrument) {
        return Market.LISTINGS.get(instrument).openingPrice() / 4;
    }

    private static long highest(int instrument) {
        return Market.LISTINGS.get(instrument).openingPrice() * 4;
    }

    private static String money(long ticks) {
        return ticks / 100 + (ticks % 100 < 10 ? ".0" : ".") + ticks % 100;
    }
}
