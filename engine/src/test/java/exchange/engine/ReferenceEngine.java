package exchange.engine;

import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.CloseAccount;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.Command.Trader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The same rules as {@link Engine}, written to be obviously right instead of fast: one flat list of
 * orders, searched from the start every time. Reservations are not stored at all but worked out from
 * the open orders, so a mistake in the real engine's bookkeeping cannot also be made here.
 */
final class ReferenceEngine {
    static final class Holder {
        AccountKind kind;
        int keyLimit;
        long cash;
        final long[] shares = new long[8];
        final List<Map.Entry<Trader, Result>> results = new ArrayList<>();
    }

    static final class Resting {
        long id;
        long account;
        int instrument;
        Side side;
        long price;
        long remaining;
    }

    record Fill(long maker, long taker, long price, long quantity) {}

    final Map<Long, Holder> accounts = new TreeMap<>();
    final List<Resting> orders = new ArrayList<>();
    final List<Fill> fills = new ArrayList<>();
    final Map<Integer, String> instruments = new HashMap<>();
    long sequence;

    Result apply(Command command) {
        sequence++;
        switch (command) {
            case ListInstrument c -> instruments.put(instruments.size(), c.symbol());
            case OpenAccount c -> {
                Holder account = new Holder();
                account.kind = c.kind();
                account.keyLimit = c.keyLimit();
                account.cash = c.cash();
                for (int i = 0; i < c.holdings().size(); i++) {
                    account.shares[i] = c.holdings().get(i);
                }
                accounts.put(sequence, account);
            }
            case CloseAccount c -> {
                if (accounts.remove(c.account()) == null) {
                    return Result.rejected(sequence, Reason.UNKNOWN_ACCOUNT);
                }
                orders.removeIf(o -> o.account == c.account());
            }
            case Trader c -> {
                return applyOnce(c);
            }
        }
        return Result.ok(sequence);
    }

    private Result applyOnce(Trader command) {
        Holder account = accounts.get(command.account());
        if (account == null) {
            return Result.rejected(sequence, Reason.UNKNOWN_ACCOUNT);
        }
        UUID key = command.key();
        for (var earlier : account.results) {
            if (earlier.getKey().key().equals(key)) {
                return earlier.getKey().equals(command)
                        ? earlier.getValue()
                        : Result.rejected(sequence, Reason.KEY_REUSED);
            }
        }
        if (account.kind == AccountKind.GUEST && account.results.size() >= account.keyLimit) {
            return Result.rejected(sequence, Reason.COMMAND_LIMIT);
        }
        Result result = switch (command) {
            case PlaceOrder c -> place(c, account);
            case CancelOrder c -> orders.removeIf(o -> o.id == c.order() && o.account == c.account())
                    ? Result.ok(sequence)
                    : Result.rejected(sequence, Reason.UNKNOWN_ORDER);
        };
        account.results.add(Map.entry(command, result));
        if (account.results.size() > account.keyLimit) {
            account.results.removeFirst();
        }
        return result;
    }

    private Result place(PlaceOrder c, Holder taker) {
        boolean market = c.type() == OrderType.MARKET;
        if (c.instrument() >= instruments.size()) return Result.rejected(sequence, Reason.UNKNOWN_INSTRUMENT);
        if (c.quantity() <= 0) return Result.rejected(sequence, Reason.INVALID_QUANTITY);
        if (market ? c.price() != 0 : c.price() <= 0) return Result.rejected(sequence, Reason.INVALID_PRICE);

        // Plan every fill first, then check the cost, then carry the plan out.
        Map<Resting, Long> plan = new java.util.LinkedHashMap<>();
        long remaining = c.quantity();
        long value = 0;
        Reason cancelled = market ? Reason.NO_LIQUIDITY : Reason.NONE;
        List<Resting> candidates = orders.stream()
                .filter(o -> o.instrument == c.instrument() && o.side != c.side())
                .filter(o -> market || (c.side() == Side.BUY ? o.price <= c.price() : o.price >= c.price()))
                .sorted(byPriority(c.side().opposite()))
                .toList();
        for (Resting maker : candidates) {
            if (remaining == 0) break;
            if (maker.account == c.account()) {
                cancelled = Reason.SELF_MATCH;
                break;
            }
            long quantity = Math.min(remaining, maker.remaining);
            plan.put(maker, quantity);
            remaining -= quantity;
            value += quantity * maker.price;
        }
        if (remaining == 0) cancelled = Reason.NONE;

        if (c.side() == Side.SELL) {
            if (c.quantity() > taker.shares[c.instrument()] - reservedShares(c.account(), c.instrument())) {
                return Result.rejected(sequence, Reason.INSUFFICIENT_SHARES);
            }
        } else if ((market ? value : c.price() * c.quantity()) > taker.cash - reservedCash(c.account())) {
            return Result.rejected(sequence, Reason.INSUFFICIENT_CASH);
        }

        plan.forEach((maker, quantity) -> {
            Holder buyer = c.side() == Side.BUY ? taker : accounts.get(maker.account);
            Holder seller = c.side() == Side.BUY ? accounts.get(maker.account) : taker;
            buyer.cash -= quantity * maker.price;
            seller.cash += quantity * maker.price;
            buyer.shares[c.instrument()] += quantity;
            seller.shares[c.instrument()] -= quantity;
            maker.remaining -= quantity;
            fills.add(new Fill(maker.id, sequence, maker.price, quantity));
        });
        orders.removeIf(o -> o.remaining == 0);

        long resting = 0;
        if (remaining > 0 && cancelled == Reason.NONE) {
            Resting rest = new Resting();
            rest.id = sequence;
            rest.account = c.account();
            rest.instrument = c.instrument();
            rest.side = c.side();
            rest.price = c.price();
            rest.remaining = remaining;
            orders.add(rest);
            resting = remaining;
        }
        return new Result(sequence, true, cancelled, c.quantity() - remaining, value, resting);
    }

    static Comparator<Resting> byPriority(Side side) {
        Comparator<Resting> byPrice = Comparator.comparingLong(o -> o.price);
        return (side == Side.BUY ? byPrice.reversed() : byPrice).thenComparingLong(o -> o.id);
    }

    List<Resting> resting(int instrument, Side side) {
        return orders.stream()
                .filter(o -> o.instrument == instrument && o.side == side)
                .sorted(byPriority(side))
                .toList();
    }

    long reservedCash(long account) {
        return orders.stream()
                .filter(o -> o.account == account && o.side == Side.BUY)
                .mapToLong(o -> o.price * o.remaining)
                .sum();
    }

    long reservedShares(long account, int instrument) {
        return orders.stream()
                .filter(o -> o.account == account && o.side == Side.SELL && o.instrument == instrument)
                .mapToLong(o -> o.remaining)
                .sum();
    }
}
