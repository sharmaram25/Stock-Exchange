package exchange.engine;

import static exchange.engine.OrderType.LIMIT;
import static exchange.engine.OrderType.MARKET;
import static exchange.engine.Side.BUY;
import static exchange.engine.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.CloseAccount;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** One case per rule. Every trader starts with 10,000 cash and 100 shares. */
class MatchingRulesTest {
    private static final int ACME = 0;
    private static final long TIME = 5_000;

    private final Engine engine = new Engine();
    private final List<Event> events = new ArrayList<>();
    private long now = TIME;
    private long alice;
    private long bob;
    private long carol;

    @BeforeEach
    void openMarket() {
        send(new ListInstrument("ACME", "Acme Rockets"));
        alice = openAccount(AccountKind.GUEST, 1_000);
        bob = openAccount(AccountKind.GUEST, 1_000);
        carol = openAccount(AccountKind.GUEST, 1_000);
    }

    // ------------------------------------------------------------ halts and auctions

    @Test
    void aTradeTooFarFromTheReferencePriceHaltsInstead() {
        int id = listWithLimits(); // 100, give or take 5
        order(alice, id, SELL, LIMIT, 105, 5);
        order(bob, id, SELL, LIMIT, 106, 5);
        Result result = order(carol, id, BUY, LIMIT, 106, 9);

        assertEquals(5, result.filledQuantity());
        assertEquals(4, result.restingQuantity());
        assertEquals(1_000 - 5 * 105 - 4 * 106, engine.account(carol).cash());
        assertEquals(TIME + 1_000, engine.instruments().get(id).auctionEnds());
        assertEquals(List.of(new View.Level(106, 4, 1)), engine.depth(id, BUY)); // crossed, and waiting
        assertEquals(List.of(new View.Level(106, 5, 1)), engine.depth(id, SELL));
    }

    @Test
    void aMarketOrderStopsAtTheBandAndPaysOnlyForWhatItGot() {
        int id = listWithLimits();
        order(alice, id, SELL, LIMIT, 104, 5);
        order(bob, id, SELL, LIMIT, 120, 5);
        Result result = order(carol, id, BUY, MARKET, 0, 9);

        assertEquals(5, result.filledQuantity());
        assertEquals(Reason.HALTED, result.reason());
        assertEquals(1_000 - 5 * 104, engine.account(carol).cash());
        assertEquals(0, engine.account(carol).reservedCash());
        assertEquals(Reason.HALTED, order(carol, id, BUY, MARKET, 0, 1).reason());
    }

    @Test
    void anAuctionTradesEverythingAtThePriceThatTradesMost() {
        int id = halted();
        order(alice, id, BUY, LIMIT, 8, 10);
        order(bob, id, BUY, LIMIT, 6, 10);
        order(carol, id, SELL, LIMIT, 5, 12);
        now += 1_000;
        events.clear();
        assertTrue(send(new Command.Reopen(id)).accepted());

        // 12 can trade at 5 or 6; 6 leaves the smaller surplus.
        assertEquals(List.of(6L, 6L), events.stream().filter(Event.Trade.class::isInstance)
                .map(e -> ((Event.Trade) e).price()).toList());
        assertEquals(List.of(new View.Level(6, 8, 1)), engine.depth(id, BUY));
        assertEquals(1_000 - 6 * 10, engine.account(alice).cash()); // had reserved 8 each
        assertEquals(6, engine.instruments().get(id).referencePrice());
        assertEquals(0, engine.instruments().get(id).auctionEnds());
    }

    @Test
    void anAuctionCancelsTheNewerOrderOfASelfMatch() {
        int id = halted();
        long older = order(alice, id, SELL, LIMIT, 5, 3).sequence();
        order(alice, id, BUY, LIMIT, 7, 3);
        now += 1_000;
        assertTrue(send(new Command.Reopen(id)).accepted());
        assertEquals(List.of(older), engine.restingOrders(id, SELL).stream().map(View.OpenOrder::id).toList());
        assertEquals(List.of(), engine.depth(id, BUY));
        assertEquals(1_000, engine.account(alice).cash());
    }

    @Test
    void reopeningWaitsForTheAuctionToEnd() {
        int id = halted();
        assertEquals(Reason.TOO_EARLY, send(new Command.Reopen(id)).reason());
        now += 1_000;
        assertTrue(send(new Command.Reopen(id)).accepted());
        assertEquals(Reason.NOT_HALTED, send(new Command.Reopen(id)).reason());
        assertEquals(Reason.UNKNOWN_INSTRUMENT, send(new Command.Reopen(9)).reason());
    }

    @Test
    void theReferenceFollowsTheMarketEveryMinute() {
        int id = listWithLimits();
        order(alice, id, SELL, LIMIT, 105, 1);
        order(bob, id, BUY, LIMIT, 105, 1);
        order(alice, id, SELL, LIMIT, 110, 1);
        now += 60_000;
        assertEquals(1, order(carol, id, BUY, LIMIT, 110, 1).filledQuantity()); // 105 is the reference now
    }

    private int listWithLimits() {
        send(new ListInstrument("CALM", "Calm Waters", 100, 500, 1_000));
        alice = send(new OpenAccount(AccountKind.BOT, "alice", 1_000, List.of(0L, 100L), 50)).sequence();
        bob = send(new OpenAccount(AccountKind.BOT, "bob", 1_000, List.of(0L, 100L), 50)).sequence();
        carol = send(new OpenAccount(AccountKind.BOT, "carol", 1_000, List.of(0L, 100L), 50)).sequence();
        return 1;
    }

    /** Halted, with an empty book. */
    private int halted() {
        int id = listWithLimits();
        long ask = order(alice, id, SELL, LIMIT, 200, 1).sequence();
        long bid = order(bob, id, BUY, LIMIT, 200, 1).sequence();
        send(new CancelOrder(alice, UUID.randomUUID(), ask));
        send(new CancelOrder(bob, UUID.randomUUID(), bid));
        return id;
    }

    // ------------------------------------------------------------ matching

    @Test
    void limitOrderRestsWhenNothingCrosses() {
        Result result = limit(alice, BUY, 10, 5);

        assertEquals(5, result.restingQuantity());
        assertEquals(List.of(new View.Level(10, 5, 1)), engine.depth(ACME, BUY));
    }

    @Test
    void tradeHappensAtTheRestingPrice() {
        limit(alice, SELL, 10, 5);
        Result result = limit(bob, BUY, 12, 5);

        assertEquals(5, result.filledQuantity());
        assertEquals(50, result.filledValue());
        assertEquals(10, engine.instruments().get(ACME).lastPrice());
    }

    @Test
    void betterPriceTradesFirst() {
        long worse = limit(alice, SELL, 11, 5).sequence();
        long better = limit(bob, SELL, 10, 5).sequence();
        limit(carol, BUY, 11, 10);

        assertEquals(List.of(better, worse), makersOfTrades());
    }

    @Test
    void earlierOrderTradesFirstAtTheSamePrice() {
        long first = limit(alice, SELL, 10, 5).sequence();
        long second = limit(bob, SELL, 10, 5).sequence();
        limit(carol, BUY, 10, 10);

        assertEquals(List.of(first, second), makersOfTrades());
    }

    @Test
    void partialFillKeepsItsPlaceInTheQueue() {
        long first = limit(alice, SELL, 10, 5).sequence();
        limit(bob, SELL, 10, 5);
        limit(carol, BUY, 10, 2);
        limit(carol, BUY, 10, 3);

        assertEquals(List.of(first, first), makersOfTrades());
    }

    @Test
    void remainderOfALimitOrderRests() {
        limit(alice, SELL, 10, 3);
        Result result = limit(bob, BUY, 10, 5);

        assertEquals(3, result.filledQuantity());
        assertEquals(2, result.restingQuantity());
        assertEquals(List.of(new View.Level(10, 2, 1)), engine.depth(ACME, BUY));
    }

    @Test
    void marketOrderWalksTheBookAndCancelsTheRest() {
        limit(alice, SELL, 10, 3);
        limit(alice, SELL, 12, 3);
        Result result = market(bob, BUY, 10);

        assertEquals(new Result(result.sequence(), true, Reason.NO_LIQUIDITY, 6, 66, 0), result);
        assertEquals(10_000 - 66, engine.account(bob).cash());
        assertTrue(engine.depth(ACME, BUY).isEmpty());
    }

    @Test
    void marketSellReleasesUnsoldShares() {
        limit(alice, BUY, 10, 3);
        market(bob, SELL, 10);

        assertEquals(new View.Holding(97, 0), engine.account(bob).holdings().get(ACME));
    }

    @Test
    void marketBuyIsRejectedWholeWhenItsFillsAreUnaffordable() {
        limit(alice, SELL, 200, 100);
        Result result = market(bob, BUY, 51);

        assertRejected(Reason.INSUFFICIENT_CASH, result);
        assertEquals(10_000, engine.account(bob).cash());
    }

    @Test
    void selfMatchCancelsTheIncomingOrderAndKeepsEarlierFills() {
        limit(bob, SELL, 9, 2);
        long resting = limit(alice, SELL, 10, 5).sequence();
        Result result = limit(alice, BUY, 10, 5);

        assertEquals(new Result(result.sequence(), true, Reason.SELF_MATCH, 2, 18, 0), result);
        assertEquals(resting, engine.account(alice).openOrders().getFirst().id());
        assertEquals(0, engine.account(alice).reservedCash());
    }

    // ------------------------------------------------------------ cash and shares

    @Test
    void acceptedBuyReservesCash() {
        limit(alice, BUY, 10, 5);

        assertEquals(9_950, engine.account(alice).cash());
        assertEquals(50, engine.account(alice).reservedCash());
    }

    @Test
    void acceptedSellReservesShares() {
        limit(alice, SELL, 10, 5);

        assertEquals(new View.Holding(95, 5), engine.account(alice).holdings().get(ACME));
    }

    @Test
    void cheaperFillReleasesTheDifference() {
        limit(alice, SELL, 10, 5);
        limit(bob, BUY, 12, 5);

        assertEquals(9_950, engine.account(bob).cash());
        assertEquals(0, engine.account(bob).reservedCash());
    }

    @Test
    void cancelReleasesTheReservation() {
        long order = limit(alice, BUY, 10, 5).sequence();
        assertTrue(cancel(alice, order).accepted());

        assertEquals(10_000, engine.account(alice).cash());
        assertTrue(engine.depth(ACME, BUY).isEmpty());
    }

    @Test
    void reservedCashCannotBeSpentTwice() {
        limit(alice, BUY, 100, 60);
        assertRejected(Reason.INSUFFICIENT_CASH, limit(alice, BUY, 100, 60));
    }

    @Test
    void shortSellingIsRejected() {
        assertRejected(Reason.INSUFFICIENT_SHARES, limit(alice, SELL, 10, 101));
    }

    // ------------------------------------------------------------ validation

    @Test
    void invalidOrdersAreRejected() {
        assertRejected(Reason.INVALID_QUANTITY, limit(alice, BUY, 10, 0));
        assertRejected(Reason.INVALID_PRICE, limit(alice, BUY, 0, 1));
        assertRejected(Reason.UNKNOWN_ACCOUNT, limit(999, BUY, 10, 1));
        assertRejected(
                Reason.UNKNOWN_INSTRUMENT, send(new PlaceOrder(alice, UUID.randomUUID(), 7, BUY, LIMIT, 10, 1)));
        assertRejected(
                Reason.INVALID_PRICE, send(new PlaceOrder(alice, UUID.randomUUID(), ACME, BUY, MARKET, 10, 1)));
    }

    @Test
    void overflowingOrderValueIsRejected() {
        assertRejected(Reason.OVERFLOW, limit(alice, BUY, Long.MAX_VALUE, 2));
        assertRejected(Reason.OVERFLOW, limit(alice, BUY, Long.MAX_VALUE, Long.MAX_VALUE));
        assertRejected(Reason.OVERFLOW, limit(alice, SELL, 1L << 32, 1L << 31));
    }

    @Test
    void issuingMoreCashThanALongCanHoldIsRejected() {
        Result result = send(new OpenAccount(AccountKind.BOT, "whale", Long.MAX_VALUE, List.of(), 10));
        assertRejected(Reason.OVERFLOW, result);
    }

    // ------------------------------------------------------------ ownership and retries

    @Test
    void nobodyCanCancelSomeoneElsesOrder() {
        long order = limit(alice, BUY, 10, 5).sequence();

        assertRejected(Reason.UNKNOWN_ORDER, cancel(bob, order));
        assertEquals(1, engine.depth(ACME, BUY).size());
    }

    @Test
    void retryReturnsTheOriginalResultWithoutTradingAgain() {
        var order = new PlaceOrder(alice, UUID.randomUUID(), ACME, BUY, LIMIT, 10, 5);
        Result first = send(order);
        events.clear();

        assertEquals(first, send(order));
        assertTrue(events.isEmpty());
        assertEquals(50, engine.account(alice).reservedCash());
    }

    @Test
    void reusingAKeyForADifferentOrderIsRejected() {
        UUID key = UUID.randomUUID();
        send(new PlaceOrder(alice, key, ACME, BUY, LIMIT, 10, 5));

        assertRejected(Reason.KEY_REUSED, send(new PlaceOrder(alice, key, ACME, BUY, LIMIT, 10, 6)));
    }

    @Test
    void guestAllowanceRunsOutButOldRetriesStillWork() {
        long guest = openAccount(AccountKind.GUEST, 1);
        var order = new PlaceOrder(guest, UUID.randomUUID(), ACME, BUY, LIMIT, 10, 5);
        Result first = send(order);

        assertRejected(Reason.COMMAND_LIMIT, limit(guest, BUY, 10, 5));
        assertEquals(first, send(order));
    }

    @Test
    void botsForgetTheirOldestKeys() {
        long bot = openAccount(AccountKind.BOT, 2);
        var order = new PlaceOrder(bot, UUID.randomUUID(), ACME, BUY, LIMIT, 1, 1);
        Result first = send(order);
        limit(bot, BUY, 1, 1);
        assertEquals(first, send(order));
        limit(bot, BUY, 1, 1);

        assertTrue(send(order).sequence() > first.sequence());
    }

    // ------------------------------------------------------------ accounts

    @Test
    void closingAnAccountCancelsItsOrdersAndRemovesItsAssets() {
        limit(alice, BUY, 10, 5);
        limit(alice, SELL, 20, 5);
        assertTrue(send(new CloseAccount(alice)).accepted());

        assertTrue(engine.depth(ACME, BUY).isEmpty());
        assertTrue(engine.depth(ACME, SELL).isEmpty());
        assertEquals(20_000, engine.cashIssued());
        assertEquals(200, engine.sharesIssued(ACME));
        assertRejected(Reason.UNKNOWN_ACCOUNT, limit(alice, BUY, 10, 5));
    }

    // ------------------------------------------------------------ helpers

    private Result send(Command command) {
        return engine.apply(engine.lastSequence() + 1, now, command, events::add);
    }

    private long openAccount(AccountKind kind, int keyLimit) {
        return send(new OpenAccount(kind, "trader", 10_000, List.of(100L), keyLimit)).sequence();
    }

    private Result limit(long account, Side side, long price, long quantity) {
        return send(new PlaceOrder(account, UUID.randomUUID(), ACME, side, LIMIT, price, quantity));
    }

    private Result order(long account, int instrument, Side side, OrderType type, long price, long quantity) {
        return send(new PlaceOrder(account, UUID.randomUUID(), instrument, side, type, price, quantity));
    }

    private Result market(long account, Side side, long quantity) {
        return send(new PlaceOrder(account, UUID.randomUUID(), ACME, side, MARKET, 0, quantity));
    }

    private Result cancel(long account, long order) {
        return send(new CancelOrder(account, UUID.randomUUID(), order));
    }

    private List<Long> makersOfTrades() {
        return events.stream()
                .filter(Event.Trade.class::isInstance)
                .map(event -> ((Event.Trade) event).makerOrder())
                .toList();
    }

    private static void assertRejected(Reason reason, Result result) {
        assertFalse(result.accepted());
        assertEquals(reason, result.reason());
    }
}
