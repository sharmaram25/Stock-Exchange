package exchange.engine;

/** A resting limit order, and a node in its price level's queue. */
public final class Order {
    final long id;
    final Account account;
    final int instrument;
    final Side side;
    final long price;
    final long quantity;
    long remaining;

    PriceLevel level;
    Order previous;
    Order next;

    Order(long id, Account account, int instrument, Side side, long price, long quantity, long remaining) {
        this.id = id;
        this.account = account;
        this.instrument = instrument;
        this.side = side;
        this.price = price;
        this.quantity = quantity;
        this.remaining = remaining;
    }

    public long id() {
        return id;
    }

    public long accountId() {
        return account.id;
    }

    public int instrument() {
        return instrument;
    }

    public Side side() {
        return side;
    }

    public long price() {
        return price;
    }

    public long quantity() {
        return quantity;
    }

    public long remaining() {
        return remaining;
    }
}
