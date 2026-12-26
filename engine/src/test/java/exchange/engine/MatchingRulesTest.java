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

    private final Engine engine = new Engine();
    private final List<Event> events = new ArrayList<>();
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
        return engine.apply(engine.lastSequence() + 1, 0, command, events::add);
    }

    private long openAccount(AccountKind kind, int keyLimit) {
        return send(new OpenAccount(kind, "trader", 10_000, List.of(100L), keyLimit)).sequence();
    }

    private Result limit(long account, Side side, long price, long quantity) {
        return send(new PlaceOrder(account, UUID.randomUUID(), ACME, side, LIMIT, price, quantity));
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
