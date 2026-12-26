package exchange.engine;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Cash, shares, open orders and remembered results of one trader. */
final class Account {
    /** The original command is kept so that reusing its key for something different is detected exactly. */
    record Remembered(Command.Trader command, Result result) {}

    final long id;
    final AccountKind kind;
    final String name;
    final long openedAt;
    final int keyLimit;

    long cash;
    long reservedCash;
    private long[] shares = new long[0];
    private long[] reservedShares = new long[0];

    /** By order ID, which is also placement order. */
    final LinkedHashMap<Long, Order> openOrders = new LinkedHashMap<>();
    /** Oldest first. */
    final LinkedHashMap<UUID, Remembered> results = new LinkedHashMap<>();

    Account(long id, AccountKind kind, String name, long openedAt, int keyLimit) {
        this.id = id;
        this.kind = kind;
        this.name = name;
        this.openedAt = openedAt;
        this.keyLimit = keyLimit;
    }

    long shares(int instrument) {
        return instrument < shares.length ? shares[instrument] : 0;
    }

    long reservedShares(int instrument) {
        return instrument < reservedShares.length ? reservedShares[instrument] : 0;
    }

    void addShares(int instrument, long quantity) {
        grow(instrument);
        shares[instrument] += quantity;
    }

    void addReservedShares(int instrument, long quantity) {
        grow(instrument);
        reservedShares[instrument] += quantity;
    }

    boolean hasUsedAllowance() {
        return kind == AccountKind.GUEST && results.size() >= keyLimit;
    }

    void remember(Command.Trader command, Result result) {
        results.put(command.key(), new Remembered(command, result));
        if (results.size() > keyLimit) {
            results.pollFirstEntry();
        }
    }

    private void grow(int instrument) {
        if (instrument >= shares.length) {
            shares = Arrays.copyOf(shares, instrument + 1);
            reservedShares = Arrays.copyOf(reservedShares, instrument + 1);
        }
    }
}
