package exchange.market;

import exchange.engine.Auction;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.View;
import exchange.market.Messages.Fill;
import exchange.market.Messages.LevelChange;
import exchange.market.Messages.OpenOrder;
import exchange.market.Messages.Trade;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The publisher's own copy of what clients can see, kept current from events so that building a message
 * never touches the engine. Used by the publisher thread only.
 */
public final class MarketView {
    private static final int RECENT_TRADES = 40;

    static final class Account {
        long cash;
        long reservedCash;
        final Messages.Holding[] holdings;
        final Map<Long, OpenOrder> orders = new LinkedHashMap<>();
        List<Fill> fills = new ArrayList<>();

        Account(int instruments) {
            holdings = new Messages.Holding[instruments];
            java.util.Arrays.fill(holdings, new Messages.Holding(0, 0));
        }
    }

    private static final class Book {
        final TreeMap<Long, Messages.Level> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, Messages.Level> asks = new TreeMap<>();
        final Deque<Trade> trades = new ArrayDeque<>();
        long lastPrice;
        /** 0 while trading normally. */
        long haltEnds;
        long referencePrice;

        /** Where trading would reopen if the auction ended now. */
        Messages.Halt halt(int instrument) {
            if (haltEnds == 0) {
                return new Messages.Halt(instrument, 0, 0, 0);
            }
            Auction.Clearing clearing = Auction.clear(levels(bids), levels(asks), referencePrice);
            return new Messages.Halt(instrument, haltEnds, clearing.price(), clearing.quantity());
        }

        private static List<View.Level> levels(TreeMap<Long, Messages.Level> side) {
            return side.values().stream().map(l -> new View.Level(l.price(), l.quantity(), l.orders())).toList();
        }

        TreeMap<Long, Messages.Level> side(Side side) {
            return side == Side.BUY ? bids : asks;
        }
    }

    private record LevelKey(int instrument, Side side, long price) {}

    /** Everything needed to start a view, copied on the engine's thread. */
    public record Seed(
            long sequence, List<View.Instrument> instruments, List<List<View.Level>> bids,
            List<List<View.Level>> asks, List<View.Account> accounts) {
        public static Seed of(Engine engine) {
            List<List<View.Level>> bids = new ArrayList<>();
            List<List<View.Level>> asks = new ArrayList<>();
            for (View.Instrument instrument : engine.instruments()) {
                bids.add(engine.depth(instrument.id(), Side.BUY));
                asks.add(engine.depth(instrument.id(), Side.SELL));
            }
            return new Seed(engine.lastSequence(), engine.instruments(), bids, asks, engine.accounts());
        }
    }

    private final List<Book> books = new ArrayList<>();
    private final Map<Long, Account> accounts = new HashMap<>();
    private long sequence;

    // Changes since the last update was sent. A level that changed many times is sent once.
    private final Map<LevelKey, LevelChange> changedLevels = new LinkedHashMap<>();
    private List<Trade> newTrades = new ArrayList<>();
    private final java.util.Set<Integer> changedHalts = new java.util.TreeSet<>();
    private final java.util.Set<Long> changedAccounts = new java.util.LinkedHashSet<>();

    public MarketView(Seed seed, MarketView earlier) {
        sequence = seed.sequence();
        for (int i = 0; i < seed.bids().size(); i++) {
            Book book = new Book();
            seed.bids().get(i).forEach(l -> book.bids.put(l.price(), level(l)));
            seed.asks().get(i).forEach(l -> book.asks.put(l.price(), level(l)));
            long traded = seed.instruments().get(i).lastPrice();
            book.lastPrice = traded > 0 ? traded : Market.LISTINGS.get(i).openingPrice();
            book.haltEnds = seed.instruments().get(i).auctionEnds();
            book.referencePrice = seed.instruments().get(i).referencePrice();
            if (earlier != null) {
                book.trades.addAll(earlier.books.get(i).trades);
            }
            books.add(book);
        }
        for (View.Account from : seed.accounts()) {
            Account account = new Account(books.size());
            account.cash = from.cash();
            account.reservedCash = from.reservedCash();
            for (int i = 0; i < from.holdings().size(); i++) {
                account.holdings[i] =
                        new Messages.Holding(from.holdings().get(i).available(), from.holdings().get(i).reserved());
            }
            from.openOrders().forEach(o -> account.orders.put(o.id(), new OpenOrder(
                    o.id(), o.instrument(), o.side(), o.price(), o.quantity(), o.remaining())));
            accounts.put(from.id(), account);
        }
    }

    public void apply(long commandSequence, long time, List<Event> events) {
        sequence = commandSequence;
        for (Event event : events) {
            switch (event) {
                case Event.LevelChanged e -> {
                    var side = books.get(e.instrument()).side(e.side());
                    if (e.quantity() == 0) {
                        side.remove(e.price());
                    } else {
                        side.put(e.price(), new Messages.Level(e.price(), e.quantity(), e.orders()));
                    }
                    changedLevels.put(new LevelKey(e.instrument(), e.side(), e.price()),
                            new LevelChange(e.instrument(), e.side(), e.price(), e.quantity(), e.orders()));
                    if (books.get(e.instrument()).haltEnds != 0) {
                        changedHalts.add(e.instrument()); // the price it would reopen at may have moved
                    }
                }
                case Event.PhaseChanged e -> {
                    books.get(e.instrument()).haltEnds = e.auctionEnds();
                    books.get(e.instrument()).referencePrice = e.referencePrice();
                    changedHalts.add(e.instrument());
                }
                case Event.Trade e -> trade(e, commandSequence, time);
                case Event.CashChanged e -> {
                    Account account = accounts.get(e.account());
                    account.cash = e.available();
                    account.reservedCash = e.reserved();
                    changedAccounts.add(e.account());
                }
                case Event.HoldingChanged e -> {
                    accounts.get(e.account()).holdings[e.instrument()] =
                            new Messages.Holding(e.available(), e.reserved());
                    changedAccounts.add(e.account());
                }
                case Event.OrderAccepted e -> accounts.get(e.account()).orders.put(e.order(), new OpenOrder(
                        e.order(), e.instrument(), e.side(), e.type() == OrderType.MARKET ? 0 : e.price(),
                        e.quantity(), e.quantity()));
                case Event.OrderCancelled e -> accounts.get(e.account()).orders.remove(e.order());
                case Event.AccountOpened e -> accounts.put(e.account(), new Account(books.size()));
                case Event.AccountClosed e -> {
                    accounts.remove(e.account());
                    changedAccounts.add(e.account());
                }
                case Event.OrderRejected _, Event.InstrumentListed _ -> { }
            }
        }
    }

    /** Sequence of the last command applied. */
    public long sequence() {
        return sequence;
    }

    private void trade(Event.Trade e, long commandSequence, long time) {
        // Unique, increasing, and small enough for JavaScript: no command causes 1,000 trades in practice,
        // and a clash would only affect how a browser labels list rows.
        Trade trade = new Trade(
                commandSequence * 1_000 + e.index() % 1_000, e.instrument(), e.price(), e.quantity(), e.takerSide(), time);
        Book book = books.get(e.instrument());
        book.lastPrice = e.price();
        book.trades.addFirst(trade);
        if (book.trades.size() > RECENT_TRADES) {
            book.trades.removeLast();
        }
        newTrades.add(trade);
        fill(e.makerAccount(), e.makerOrder(), e.takerSide().opposite(), trade);
        fill(e.takerAccount(), e.takerOrder(), e.takerSide(), trade);
    }

    private void fill(long accountId, long orderId, Side side, Trade trade) {
        Account account = accounts.get(accountId);
        account.orders.computeIfPresent(orderId, (id, order) -> order.remaining() == trade.quantity()
                ? null
                : new OpenOrder(id, order.instrument(), side, order.price(), order.quantity(),
                        order.remaining() - trade.quantity()));
        account.fills.add(new Fill(
                trade.id(), orderId, trade.instrument(), side, trade.price(), trade.quantity(), trade.time()));
    }

    /** The changes since the last call. */
    public Messages.Update takeUpdate(long previous) {
        var update = new Messages.Update(
                "update", previous, sequence, List.copyOf(changedLevels.values()), newTrades,
                changedHalts.stream().map(i -> books.get(i).halt(i)).toList());
        changedHalts.clear();
        changedLevels.clear();
        newTrades = new ArrayList<>();
        return update;
    }

    public java.util.Set<Long> takeChangedAccounts() {
        var changed = java.util.Set.copyOf(changedAccounts);
        changedAccounts.clear();
        return changed;
    }

    public List<Messages.Book> books() {
        List<Messages.Book> result = new ArrayList<>();
        for (int i = 0; i < books.size(); i++) {
            Book book = books.get(i);
            Market.Listing listing = Market.LISTINGS.get(i);
            result.add(new Messages.Book(i, listing.symbol(), listing.name(), book.lastPrice, listing.openingPrice(),
                    List.copyOf(book.bids.values()), List.copyOf(book.asks.values()),
                    book.haltEnds == 0 ? null : book.halt(i)));
        }
        return result;
    }

    public List<Trade> recentTrades() {
        return books.stream().flatMap(book -> book.trades.stream()).toList();
    }

    /** Null if there is no such account. Fills are included once, then forgotten. */
    public Messages.Account takeAccount(long id) {
        Account account = accounts.get(id);
        if (account == null) {
            return null;
        }
        List<Fill> fills = account.fills;
        account.fills = new ArrayList<>();
        return new Messages.Account(
                "account", id, sequence, account.cash, account.reservedCash, List.of(account.holdings),
                List.copyOf(account.orders.values()), fills);
    }

    public void forgetFills(long id) {
        Account account = accounts.get(id);
        if (account != null) {
            account.fills.clear();
        }
    }

    public boolean hasAccount(long id) {
        return accounts.containsKey(id);
    }

    public long lastPrice(int instrument) {
        return books.get(instrument).lastPrice;
    }

    private static Messages.Level level(View.Level level) {
        return new Messages.Level(level.price(), level.quantity(), level.orders());
    }
}
