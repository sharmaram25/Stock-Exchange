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
    final Map<Integer, ListInstrument> instruments = new HashMap<>();
    /** Per instrument: the reference price, since when, when a halt ends (or 0), and the last trade. */
    final Map<Integer, long[]> phases = new HashMap<>();
    static final int REFERENCE = 0;
    static final int SINCE = 1;
    static final int ENDS = 2;
    static final int LAST = 3;
    long sequence;
    long now;

    Result apply(long time, Command command) {
        sequence++;
        now = time;
        switch (command) {
            case ListInstrument c -> {
                phases.put(instruments.size(), new long[] {c.referencePrice(), now, 0, 0});
                instruments.put(instruments.size(), c);
            }
            case Command.BeginTerm c -> {}
            case Command.Reopen c -> {
                return reopen(c.instrument());
            }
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
        long[] phase = phases.get(c.instrument());
        if (now - phase[SINCE] >= 60_000 && phase[LAST] > 0) {
            phase[REFERENCE] = phase[LAST];
            phase[SINCE] = now;
        }
        if (c.quantity() <= 0) return Result.rejected(sequence, Reason.INVALID_QUANTITY);
        if (market ? c.price() != 0 : c.price() <= 0) return Result.rejected(sequence, Reason.INVALID_PRICE);
        if (market && phase[ENDS] != 0) return Result.rejected(sequence, Reason.HALTED);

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
        boolean halt = false;
        for (Resting maker : phase[ENDS] != 0 ? List.<Resting>of() : candidates) {
            if (remaining == 0) break;
            if (outsideBand(c.instrument(), maker.price)) {
                halt = true;
                cancelled = market ? Reason.HALTED : Reason.NONE;
                break;
            }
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
            phase[LAST] = maker.price;
        });
        if (halt) phase[ENDS] = now + instruments.get(c.instrument()).auctionMillis();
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

    private boolean outsideBand(int instrument, long price) {
        long reference = phases.get(instrument)[REFERENCE];
        int band = instruments.get(instrument).bandBasisPoints();
        return band > 0 && Math.abs(price - reference) > reference * band / 10_000;
    }

    /** Tries every price there is, instead of being clever about it. */
    private Result reopen(int instrument) {
        long[] phase = phases.get(instrument);
        if (phase[ENDS] == 0) return Result.rejected(sequence, Reason.NOT_HALTED);
        if (now < phase[ENDS]) return Result.rejected(sequence, Reason.TOO_EARLY);

        boolean traded = false;
        while (true) {
            long price = 0;
            long most = 0;
            List<Resting> all = orders.stream().filter(o -> o.instrument == instrument).toList();
            for (long candidate = 1; candidate <= all.stream().mapToLong(o -> o.price).max().orElse(0); candidate++) {
                long at = candidate;
                if (all.stream().noneMatch(o -> o.price == at)) continue; // only prices someone named
                long quantity = Math.min(demand(all, at), supply(all, at));
                boolean better = quantity > most;
                if (quantity == most && most > 0) {
                    long surplus = Math.abs(demand(all, at) - supply(all, at));
                    long bestSurplus = Math.abs(demand(all, price) - supply(all, price));
                    better = surplus < bestSurplus || surplus == bestSurplus
                            && Math.abs(at - phase[REFERENCE]) < Math.abs(price - phase[REFERENCE]);
                }
                if (better) {
                    price = at;
                    most = quantity;
                }
            }
            if (most == 0) break;
            while (tradeOnce(instrument, price)) {}
            traded = true;
        }
        List<Resting> bids = resting(instrument, Side.BUY);
        List<Resting> asks = resting(instrument, Side.SELL);
        if (traded && fillsNow > 0) {
            phase[REFERENCE] = phase[LAST];
        } else if (!bids.isEmpty() && !asks.isEmpty()) {
            phase[REFERENCE] = (bids.getFirst().price + asks.getFirst().price) / 2;
        } else if (!bids.isEmpty() || !asks.isEmpty()) {
            phase[REFERENCE] = (bids.isEmpty() ? asks : bids).getFirst().price;
        }
        fillsNow = 0;
        phase[SINCE] = now;
        phase[ENDS] = 0;
        return Result.ok(sequence);
    }

    private int fillsNow;

    /** The best buyer against the best seller at the auction price. False when nobody is left. */
    private boolean tradeOnce(int instrument, long price) {
        List<Resting> bids = resting(instrument, Side.BUY).stream().filter(o -> o.price >= price).toList();
        List<Resting> asks = resting(instrument, Side.SELL).stream().filter(o -> o.price <= price).toList();
        if (bids.isEmpty() || asks.isEmpty()) return false;
        Resting buy = bids.getFirst();
        Resting sell = asks.getFirst();
        if (buy.account == sell.account) {
            orders.remove(buy.id > sell.id ? buy : sell);
            return true;
        }
        long quantity = Math.min(buy.remaining, sell.remaining);
        accounts.get(buy.account).cash -= price * quantity;
        accounts.get(sell.account).cash += price * quantity;
        accounts.get(buy.account).shares[instrument] += quantity;
        accounts.get(sell.account).shares[instrument] -= quantity;
        buy.remaining -= quantity;
        sell.remaining -= quantity;
        orders.removeIf(o -> o.remaining == 0);
        fills.add(new Fill(Math.min(buy.id, sell.id), Math.max(buy.id, sell.id), price, quantity));
        phases.get(instrument)[LAST] = price;
        fillsNow++;
        return true;
    }

    private static long demand(List<Resting> all, long price) {
        return all.stream().filter(o -> o.side == Side.BUY && o.price >= price).mapToLong(o -> o.remaining).sum();
    }

    private static long supply(List<Resting> all, long price) {
        return all.stream().filter(o -> o.side == Side.SELL && o.price <= price).mapToLong(o -> o.remaining).sum();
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
