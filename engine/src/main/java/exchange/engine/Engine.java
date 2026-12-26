package exchange.engine;

import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.CloseAccount;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.Command.Reopen;
import exchange.engine.Command.Trader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

/**
 * The exchange as a deterministic state machine: the same commands always give the same state, events
 * and results. It must only be used by one thread at a time.
 *
 * <p>Every command is validated completely before anything is changed, so a rejection never leaves a
 * partial change behind.
 */
public final class Engine {

    static final class Instrument {
        final String symbol;
        final String name;
        final OrderBook book = new OrderBook();
        /** Shares in circulation: the total over all accounts, available and reserved. */
        long issued;
        /** Price of the latest trade, or 0 before the first. */
        long lastPrice;

        /** How far from the reference price a trade may be; 0 means any distance. */
        final int bandBasisPoints;
        final long auctionMillis;
        /** What moves are measured against: the last trade when the current minute began. */
        long referencePrice;
        long referenceSince;
        /** While halted, when trading may resume; otherwise 0. */
        long auctionEnds;

        Instrument(String symbol, String name, int bandBasisPoints, long auctionMillis) {
            this.symbol = symbol;
            this.name = name;
            this.bandBasisPoints = bandBasisPoints;
            this.auctionMillis = auctionMillis;
        }

        boolean isHalted() {
            return auctionEnds != 0;
        }

        void moveReference(long timestamp) {
            if (timestamp - referenceSince >= REFERENCE_MILLIS && lastPrice > 0) {
                referencePrice = lastPrice;
                referenceSince = timestamp;
            }
        }

        boolean allowsTradeAt(long price) {
            if (bandBasisPoints == 0) {
                return true;
            }
            // Split up so that it cannot overflow.
            long band = referencePrice / 10_000 * bandBasisPoints + referencePrice % 10_000 * bandBasisPoints / 10_000;
            return Math.abs(price - referencePrice) <= band;
        }
    }

    private static final long REFERENCE_MILLIS = 60_000;

    final List<Instrument> instruments = new ArrayList<>();
    /** By ID, which is also creation order. Linked, so iteration order is deterministic. */
    final LinkedHashMap<Long, Account> accounts = new LinkedHashMap<>();
    /** Cash in circulation: the total over all accounts, available and reserved. */
    long cashIssued;
    long lastSequence;
    long lastTimestamp;

    /**
     * Applies one command.
     *
     * @param sequence must be exactly one more than the previous command's
     * @param events   receives each change as it happens
     */
    public Result apply(long sequence, long timestamp, Command command, Consumer<Event> events) {
        if (sequence != lastSequence + 1) {
            throw new IllegalStateException("Expected sequence " + (lastSequence + 1) + " but got " + sequence);
        }
        lastSequence = sequence;
        lastTimestamp = timestamp;
        return switch (command) {
            case Trader trader -> applyOnce(sequence, trader, events);
            case ListInstrument list -> listInstrument(sequence, list, events);
            case OpenAccount open -> openAccount(sequence, timestamp, open, events);
            case CloseAccount close -> closeAccount(sequence, close, events);
            case Command.BeginTerm begin -> Result.ok(sequence);
            case Reopen reopen -> reopen(sequence, timestamp, reopen, events);
        };
    }

    /** Executes a trader's command, unless its key was used before: then the first result is returned. */
    private Result applyOnce(long sequence, Trader command, Consumer<Event> events) {
        Account account = accounts.get(command.account());
        if (account == null) {
            return Result.rejected(sequence, Reason.UNKNOWN_ACCOUNT);
        }
        Account.Remembered earlier = account.results.get(command.key());
        if (earlier != null) {
            return earlier.command().equals(command)
                    ? earlier.result()
                    : Result.rejected(sequence, Reason.KEY_REUSED);
        }
        if (account.hasUsedAllowance()) {
            return Result.rejected(sequence, Reason.COMMAND_LIMIT);
        }
        Result result = switch (command) {
            case PlaceOrder place -> placeOrder(sequence, account, place, events);
            case CancelOrder cancel -> cancelOrder(sequence, account, cancel, events);
        };
        account.remember(command, result);
        return result;
    }

    // ---------------------------------------------------------------- orders

    private Result placeOrder(long sequence, Account account, PlaceOrder order, Consumer<Event> events) {
        Reason problem = validate(account, order);
        if (problem != Reason.NONE) {
            events.accept(new Event.OrderRejected(sequence, account.id, problem));
            return Result.rejected(sequence, problem);
        }
        Instrument instrument = instruments.get(order.instrument());
        reserve(account, order, instrument);
        events.accept(new Event.OrderAccepted(
                sequence, account.id, order.instrument(), order.side(), order.type(), order.price(), order.quantity()));
        return match(sequence, account, order, instrument, events);
    }

    private Reason validate(Account account, PlaceOrder order) {
        if (order.instrument() < 0 || order.instrument() >= instruments.size()) {
            return Reason.UNKNOWN_INSTRUMENT;
        }
        Instrument instrument = instruments.get(order.instrument());
        instrument.moveReference(lastTimestamp);
        if (order.quantity() <= 0) {
            return Reason.INVALID_QUANTITY;
        }
        boolean market = order.type() == OrderType.MARKET;
        if (market ? order.price() != 0 : order.price() <= 0) {
            return Reason.INVALID_PRICE;
        }
        if (market && instrument.isHalted()) {
            return Reason.HALTED;
        }
        if (order.price() > Long.MAX_VALUE / order.quantity()) { // price × quantity would not fit in a long
            return Reason.OVERFLOW;
        }
        if (order.side() == Side.SELL) {
            return order.quantity() <= account.shares(order.instrument()) ? Reason.NONE : Reason.INSUFFICIENT_SHARES;
        }
        long cost = market
                ? marketBuyCost(account, order.quantity(), instrument)
                : order.price() * order.quantity();
        return cost >= 0 && cost <= account.cash ? Reason.NONE : Reason.INSUFFICIENT_CASH;
    }

    /** Cost of what a market buy would fill right now, or -1 if the account cannot pay for it. */
    private static long marketBuyCost(Account account, long quantity, Instrument instrument) {
        long cost = 0;
        for (PriceLevel level : instrument.book.side(Side.SELL).values()) {
            if (!instrument.allowsTradeAt(level.price)) {
                return cost;
            }
            for (Order maker = level.first; maker != null; maker = maker.next) {
                if (quantity == 0 || maker.account == account) {
                    return cost;
                }
                long fill = Math.min(quantity, maker.remaining);
                // Dividing instead of multiplying: the product could overflow, this cannot.
                if ((account.cash - cost) / level.price < fill) {
                    return -1;
                }
                cost += level.price * fill;
                quantity -= fill;
            }
        }
        return cost;
    }

    private static void reserve(Account account, PlaceOrder order, Instrument instrument) {
        if (order.side() == Side.SELL) {
            account.addShares(order.instrument(), -order.quantity());
            account.addReservedShares(order.instrument(), order.quantity());
        } else {
            long cost = order.type() == OrderType.MARKET
                    ? marketBuyCost(account, order.quantity(), instrument)
                    : order.price() * order.quantity();
            account.cash -= cost;
            account.reservedCash += cost;
        }
    }

    private Result match(
            long sequence, Account taker, PlaceOrder order, Instrument instrument, Consumer<Event> events) {
        OrderBook book = instrument.book;
        boolean market = order.type() == OrderType.MARKET;
        Side opposite = order.side().opposite();
        long remaining = order.quantity();
        long filledValue = 0;
        int trades = 0;
        Reason cancelled = Reason.NONE;

        // While halted, orders only collect; the book may then be crossed until the auction.
        while (remaining > 0 && !instrument.isHalted()) {
            PriceLevel level = book.best(opposite);
            if (level == null || !market && !OrderBook.crosses(order.side(), order.price(), level)) {
                cancelled = market ? Reason.NO_LIQUIDITY : Reason.NONE;
                break;
            }
            if (!instrument.allowsTradeAt(level.price)) {
                halt(order.instrument(), events);
                cancelled = market ? Reason.HALTED : Reason.NONE;
                break;
            }
            Order maker = level.first;
            if (maker.account == taker) {
                cancelled = Reason.SELF_MATCH;
                break;
            }
            long quantity = Math.min(remaining, maker.remaining);
            // A market buy reserved exactly its cost, so its "limit" is each fill's own price.
            long takerLimit = market ? maker.price : order.price();
            settle(order.side(), taker, takerLimit, maker, quantity);
            level.reduce(maker, quantity);
            if (maker.remaining == 0) {
                book.remove(maker);
                maker.account.openOrders.remove(maker.id);
            }
            remaining -= quantity;
            filledValue += maker.price * quantity;
            instrument.lastPrice = maker.price;

            events.accept(new Event.Trade(
                    trades++, order.instrument(), maker.price, quantity,
                    maker.id, maker.account.id, sequence, taker.id, order.side()));
            emitLevel(order.instrument(), opposite, level, events);
            emitBalances(maker.account, order.instrument(), events);
        }

        long resting = 0;
        if (remaining > 0 && cancelled == Reason.NONE) {
            Order rest = new Order(
                    sequence, taker, order.instrument(), order.side(), order.price(), order.quantity(), remaining);
            PriceLevel level = book.add(rest);
            taker.openOrders.put(rest.id, rest);
            emitLevel(order.instrument(), order.side(), level, events);
            resting = remaining;
        } else if (remaining > 0) {
            // Market buys only reserved the cost of their fills, so nothing is left to release.
            if (!(market && order.side() == Side.BUY)) {
                release(taker, order.instrument(), order.side(), order.price(), remaining);
            }
            events.accept(new Event.OrderCancelled(sequence, taker.id, order.instrument(), remaining, cancelled));
        }
        emitBalances(taker, order.instrument(), events);
        return new Result(sequence, true, cancelled, order.quantity() - remaining, filledValue, resting);
    }

    // ---------------------------------------------------------------- halts and auctions

    private void halt(int id, Consumer<Event> events) {
        Instrument instrument = instruments.get(id);
        instrument.auctionEnds = lastTimestamp + instrument.auctionMillis;
        events.accept(new Event.PhaseChanged(id, instrument.auctionEnds, instrument.referencePrice));
    }

    private Result reopen(long sequence, long timestamp, Reopen command, Consumer<Event> events) {
        int id = command.instrument();
        if (id < 0 || id >= instruments.size()) {
            return Result.rejected(sequence, Reason.UNKNOWN_INSTRUMENT);
        }
        Instrument instrument = instruments.get(id);
        if (!instrument.isHalted()) {
            return Result.rejected(sequence, Reason.NOT_HALTED);
        }
        if (timestamp < instrument.auctionEnds) {
            return Result.rejected(sequence, Reason.TOO_EARLY);
        }

        int trades = 0;
        // Once is enough, unless self-matches were cancelled: that can leave the book crossed at another price.
        for (Auction.Clearing clearing; (clearing = clearing(id)).quantity() > 0; ) {
            trades = uncross(id, clearing.price(), trades, events);
        }

        PriceLevel bid = instrument.book.best(Side.BUY);
        PriceLevel ask = instrument.book.best(Side.SELL);
        if (trades > 0) {
            instrument.referencePrice = instrument.lastPrice;
        } else if (bid != null && ask != null) {
            instrument.referencePrice = bid.price + (ask.price - bid.price) / 2;
        } else if (bid != null || ask != null) {
            instrument.referencePrice = bid != null ? bid.price : ask.price;
        }
        instrument.referenceSince = timestamp;
        instrument.auctionEnds = 0;
        events.accept(new Event.PhaseChanged(id, 0, instrument.referencePrice));
        return Result.ok(sequence);
    }

    private Auction.Clearing clearing(int id) {
        return Auction.clear(depth(id, Side.BUY), depth(id, Side.SELL), instruments.get(id).referencePrice);
    }

    /** Trades everything that crosses at one price, best and oldest orders first. */
    private int uncross(int id, long price, int trades, Consumer<Event> events) {
        Instrument instrument = instruments.get(id);
        while (true) {
            PriceLevel bids = instrument.book.best(Side.BUY);
            PriceLevel asks = instrument.book.best(Side.SELL);
            if (bids == null || asks == null || bids.price < price || asks.price > price) {
                return trades;
            }
            Order buy = bids.first;
            Order sell = asks.first;
            Order newer = buy.id > sell.id ? buy : sell;
            Order older = newer == buy ? sell : buy;
            if (buy.account == sell.account) {
                cancelResting(newer, Reason.SELF_MATCH, events);
                continue;
            }
            long quantity = Math.min(buy.remaining, sell.remaining);
            exchange(buy.account, buy.price, sell.account, id, price, quantity);
            for (Order order : List.of(buy, sell)) {
                order.level.reduce(order, quantity);
            }
            instrument.lastPrice = price;
            events.accept(new Event.Trade(
                    trades++, id, price, quantity, older.id, older.account.id, newer.id, newer.account.id, newer.side));
            for (Order order : List.of(buy, sell)) {
                if (order.remaining == 0) {
                    instrument.book.remove(order);
                    order.account.openOrders.remove(order.id);
                }
                emitLevel(id, order.side, order == buy ? bids : asks, events);
                emitBalances(order.account, id, events);
            }
        }
    }

    /** Moves cash and shares for one fill, at the maker's price. */
    private static void settle(Side takerSide, Account taker, long takerLimit, Order maker, long quantity) {
        Account buyer = takerSide == Side.BUY ? taker : maker.account;
        Account seller = takerSide == Side.BUY ? maker.account : taker;
        long buyerLimit = takerSide == Side.BUY ? takerLimit : maker.price;

        exchange(buyer, buyerLimit, seller, maker.instrument, maker.price, quantity);
    }

    private static void exchange(
            Account buyer, long buyerLimit, Account seller, int instrument, long price, long quantity) {
        buyer.reservedCash -= buyerLimit * quantity;
        buyer.cash += (buyerLimit - price) * quantity; // the fill was cheaper than reserved
        buyer.addShares(instrument, quantity);
        seller.addReservedShares(instrument, -quantity);
        seller.cash += price * quantity;
    }

    private static void release(Account account, int instrument, Side side, long price, long quantity) {
        if (side == Side.BUY) {
            account.reservedCash -= price * quantity;
            account.cash += price * quantity;
        } else {
            account.addReservedShares(instrument, -quantity);
            account.addShares(instrument, quantity);
        }
    }

    private Result cancelOrder(long sequence, Account account, CancelOrder cancel, Consumer<Event> events) {
        // Looking only at the account's own orders means nobody can cancel, or detect, someone else's.
        Order order = account.openOrders.get(cancel.order());
        if (order == null) {
            return Result.rejected(sequence, Reason.UNKNOWN_ORDER);
        }
        cancelResting(order, Reason.REQUESTED, events);
        return Result.ok(sequence);
    }

    private void cancelResting(Order order, Reason reason, Consumer<Event> events) {
        PriceLevel level = instruments.get(order.instrument).book.remove(order);
        order.account.openOrders.remove(order.id);
        release(order.account, order.instrument, order.side, order.price, order.remaining);
        events.accept(new Event.OrderCancelled(order.id, order.account.id, order.instrument, order.remaining, reason));
        emitLevel(order.instrument, order.side, level, events);
        emitBalances(order.account, order.instrument, events);
    }

    private static void emitLevel(int instrument, Side side, PriceLevel level, Consumer<Event> events) {
        events.accept(new Event.LevelChanged(instrument, side, level.price, level.quantity, level.orders));
    }

    private static void emitBalances(Account account, int instrument, Consumer<Event> events) {
        events.accept(new Event.CashChanged(account.id, account.cash, account.reservedCash));
        events.accept(new Event.HoldingChanged(
                account.id, instrument, account.shares(instrument), account.reservedShares(instrument)));
    }

    // ---------------------------------------------------------------- administration

    private Result listInstrument(long sequence, ListInstrument list, Consumer<Event> events) {
        if (instruments.stream().anyMatch(i -> i.symbol.equals(list.symbol()))) {
            return Result.rejected(sequence, Reason.DUPLICATE_SYMBOL);
        }
        if (list.bandBasisPoints() < 0 || list.auctionMillis() < 0
                || list.bandBasisPoints() > 0 && list.referencePrice() <= 0) {
            return Result.rejected(sequence, Reason.INVALID_AMOUNT);
        }
        Instrument instrument =
                new Instrument(list.symbol(), list.name(), list.bandBasisPoints(), list.auctionMillis());
        instrument.referencePrice = list.referencePrice();
        instrument.referenceSince = lastTimestamp;
        instruments.add(instrument);
        events.accept(new Event.InstrumentListed(instruments.size() - 1, list.symbol(), list.name()));
        return Result.ok(sequence);
    }

    private Result openAccount(long sequence, long timestamp, OpenAccount open, Consumer<Event> events) {
        if (open.cash() < 0 || open.keyLimit() <= 0 || open.holdings().stream().anyMatch(h -> h < 0)) {
            return Result.rejected(sequence, Reason.INVALID_AMOUNT);
        }
        if (open.holdings().size() > instruments.size()) {
            return Result.rejected(sequence, Reason.UNKNOWN_INSTRUMENT);
        }
        // Capping what is in circulation at Long.MAX_VALUE means no balance can ever overflow.
        if (cashIssued + open.cash() < 0) {
            return Result.rejected(sequence, Reason.OVERFLOW);
        }
        for (int i = 0; i < open.holdings().size(); i++) {
            if (instruments.get(i).issued + open.holdings().get(i) < 0) {
                return Result.rejected(sequence, Reason.OVERFLOW);
            }
        }

        Account account = new Account(sequence, open.kind(), open.name(), timestamp, open.keyLimit());
        account.cash = open.cash();
        cashIssued += open.cash();
        accounts.put(account.id, account);
        events.accept(new Event.AccountOpened(account.id, account.kind, account.name));
        events.accept(new Event.CashChanged(account.id, account.cash, 0));
        for (int i = 0; i < open.holdings().size(); i++) {
            long quantity = open.holdings().get(i);
            account.addShares(i, quantity);
            instruments.get(i).issued += quantity;
            events.accept(new Event.HoldingChanged(account.id, i, quantity, 0));
        }
        return Result.ok(sequence);
    }

    private Result closeAccount(long sequence, CloseAccount close, Consumer<Event> events) {
        Account account = accounts.get(close.account());
        if (account == null) {
            return Result.rejected(sequence, Reason.UNKNOWN_ACCOUNT);
        }
        for (Order order : List.copyOf(account.openOrders.values())) {
            cancelResting(order, Reason.ACCOUNT_CLOSED, events);
        }
        cashIssued -= account.cash;
        for (int i = 0; i < instruments.size(); i++) {
            instruments.get(i).issued -= account.shares(i);
        }
        accounts.remove(account.id);
        events.accept(new Event.AccountClosed(account.id));
        return Result.ok(sequence);
    }

    // ---------------------------------------------------------------- read access

    public long lastSequence() {
        return lastSequence;
    }

    public long lastTimestamp() {
        return lastTimestamp;
    }

    public long cashIssued() {
        return cashIssued;
    }

    public long sharesIssued(int instrument) {
        return instruments.get(instrument).issued;
    }

    public List<View.Instrument> instruments() {
        List<View.Instrument> views = new ArrayList<>();
        for (Instrument instrument : instruments) {
            views.add(new View.Instrument(views.size(), instrument.symbol, instrument.name, instrument.lastPrice,
                    instrument.referencePrice, instrument.auctionEnds));
        }
        return views;
    }

    /** All price levels on one side, best first. */
    public List<View.Level> depth(int instrument, Side side) {
        return instruments.get(instrument).book.side(side).values().stream()
                .map(level -> new View.Level(level.price, level.quantity, level.orders))
                .toList();
    }

    /** All resting orders on one side, in the order they would trade. */
    public List<View.OpenOrder> restingOrders(int instrument, Side side) {
        List<View.OpenOrder> orders = new ArrayList<>();
        for (PriceLevel level : instruments.get(instrument).book.side(side).values()) {
            for (Order order = level.first; order != null; order = order.next) {
                orders.add(View.of(order));
            }
        }
        return orders;
    }

    /** Null if there is no such account. */
    public View.Account account(long id) {
        Account account = accounts.get(id);
        return account == null ? null : View.of(account, instruments.size());
    }

    /** Null if there is no such account. */
    public AccountKind accountKind(long id) {
        Account account = accounts.get(id);
        return account == null ? null : account.kind;
    }

    public List<View.Account> accounts() {
        return accounts.values().stream().map(a -> View.of(a, instruments.size())).toList();
    }
}
