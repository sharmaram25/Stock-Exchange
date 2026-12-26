package exchange.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.CloseAccount;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.Tuple;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.statistics.Statistics;

/**
 * Random command streams against the reference engine. Few accounts, few prices and small quantities make
 * crossing, partial fills, self-matches and running out of money all common.
 */
class EnginePropertyTest {
    private static final int INSTRUMENTS = 2;
    private static final long STEP_MILLIS = 1_000;

    /** A command described relative to what exists when it runs, so shrinking keeps it meaningful. */
    sealed interface Step {
        record Place(int account, int instrument, Side side, OrderType type, long price, long quantity)
                implements Step {}

        record Cancel(int account, int order) implements Step {}

        record Retry(int command) implements Step {}

        record ReuseKey(int command, long quantity) implements Step {}

        record Open(AccountKind kind, long cash, long shares, int keyLimit) implements Step {}

        record Close(int account) implements Step {}

        record Reopen(int instrument) implements Step {}
    }

    /** Turns steps into concrete commands. */
    private static final class Script {
        record Sent(long order, long account) {}

        final List<Long> accounts = new ArrayList<>();
        final List<Sent> orders = new ArrayList<>(List.of(new Sent(-1, -1)));
        final List<Command.Trader> sent = new ArrayList<>();
        int keys;

        Command next(Step step) {
            Command command = switch (step) {
                case Step.Open s -> new OpenAccount(
                        s.kind, "t", s.cash, List.of(s.shares, s.shares / 2), s.keyLimit);
                case Step.Close s -> new CloseAccount(accounts.size() > 1 ? pick(accounts, s.account) : -1);
                case Step.Place s -> new PlaceOrder(
                        pick(accounts, s.account), new UUID(0, ++keys), s.instrument, s.side, s.type,
                        s.type == OrderType.MARKET ? 0 : s.price, s.quantity);
                case Step.Cancel s -> {
                    // Mostly recent orders cancelled by their owner, sometimes a stranger's attempt.
                    Sent target = orders.get(Math.max(0, orders.size() - 1 - s.order % 40));
                    long account = s.account % 4 == 0 ? pick(accounts, s.account) : target.account;
                    yield new CancelOrder(account, new UUID(0, ++keys), target.order);
                }
                case Step.Reopen s -> new Command.Reopen(s.instrument);
                case Step.Retry s -> sent.isEmpty() ? new CloseAccount(-1) : pick(sent, s.command);
                case Step.ReuseKey s -> {
                    if (sent.isEmpty()) {
                        yield new CloseAccount(-1);
                    }
                    Command.Trader old = pick(sent, s.command);
                    yield new PlaceOrder(old.account(), old.key(), 0, Side.BUY, OrderType.LIMIT, 1, s.quantity);
                }
            };
            if (command instanceof Command.Trader trader) {
                sent.add(trader);
            }
            return command;
        }

        void ran(Command command, long sequence) {
            if (command instanceof OpenAccount) {
                accounts.add(sequence);
            } else if (command instanceof CloseAccount close) {
                accounts.remove(close.account());
            } else if (command instanceof PlaceOrder place) {
                orders.add(new Sent(sequence, place.account()));
            }
        }

        private static <T> T pick(List<T> from, int index) {
            return from.get(index % from.size());
        }
    }

    @Property(tries = 2500, edgeCases = EdgeCasesMode.NONE)
    void matchesTheReferenceEngineAndKeepsEveryInvariant(@ForAll("streams") List<Step> steps) {
        Engine engine = new Engine();
        ReferenceEngine reference = new ReferenceEngine();
        List<Event> events = new ArrayList<>();
        Script script = new Script();

        for (Command command : opening()) {
            engine.apply(engine.lastSequence() + 1, 0, command, events::add);
            reference.apply(0, command);
            script.ran(command, engine.lastSequence());
        }

        for (Step step : steps) {
            Command command = script.next(step);
            long time = engine.lastSequence() * STEP_MILLIS;
            Result actual = engine.apply(engine.lastSequence() + 1, time, command, events::add);
            Result expected = reference.apply(time, command);
            script.ran(command, engine.lastSequence());

            assertEquals(expected, actual, () -> "Result of " + command);
            if (command instanceof Command.Reopen && actual.accepted()) {
                Statistics.label("auctions").collect(!events.stream().anyMatch(Event.Trade.class::isInstance)
                        ? "nothing crossed"
                        : events.stream().anyMatch(Event.OrderCancelled.class::isInstance) ? "self-match" : "traded");
            }
            Statistics.collect(actual.filledQuantity() > 0 ? "TRADED" : "NOT TRADED", actual.reason());
            assertSameTrades(reference, events);
            assertSameState(reference, engine);
            assertInvariants(engine);
        }
        // Fails if the generator ever stops reaching the rare cases, which would make this test hollow.
        Statistics.coverage(coverage -> {
            for (Reason reason : List.of(
                    Reason.SELF_MATCH, Reason.NO_LIQUIDITY, Reason.INSUFFICIENT_CASH, Reason.INSUFFICIENT_SHARES,
                    Reason.KEY_REUSED, Reason.COMMAND_LIMIT, Reason.UNKNOWN_ACCOUNT, Reason.UNKNOWN_ORDER,
                    Reason.HALTED, Reason.NOT_HALTED, Reason.TOO_EARLY)) {
                coverage.check("NOT TRADED", reason).count(count -> count > 100);
            }
            coverage.check("TRADED", Reason.SELF_MATCH).count(count -> count > 100);
            coverage.check("TRADED", Reason.NONE).count(count -> count > 10_000);
            coverage.check("TRADED", Reason.HALTED).count(count -> count > 100);
        });
        Statistics.label("auctions").coverage(coverage -> {
            coverage.check("traded").count(count -> count > 500);
            coverage.check("self-match").count(count -> count > 100);
            coverage.check("nothing crossed").count(count -> count > 100);
        });
    }

    @Property(tries = 300, edgeCases = EdgeCasesMode.NONE)
    void replayAndSnapshotsReproduceTheSameState(@ForAll("streams") List<Step> steps, @ForAll int cut) {
        Engine live = new Engine();
        List<byte[]> log = new ArrayList<>();
        List<Event> liveEvents = new ArrayList<>();
        Script script = new Script();
        List<Command> commands = new ArrayList<>(opening());
        commands.forEach(c -> {
            run(live, c, log, liveEvents);
            script.ran(c, live.lastSequence());
        });
        steps.forEach(step -> {
            Command command = script.next(step);
            run(live, command, log, liveEvents);
            script.ran(command, live.lastSequence());
        });

        // Replay from encoded commands, swapping in a restored snapshot at a random point.
        Engine replayed = new Engine();
        List<Event> replayedEvents = new ArrayList<>();
        int snapshotAt = Math.floorMod(cut, log.size());
        for (int i = 0; i < log.size(); i++) {
            if (i == snapshotAt) {
                byte[] state = StateCodec.write(replayed);
                replayed = StateCodec.read(state);
                assertArrayEquals(state, StateCodec.write(replayed));
            }
            replayed.apply(i + 1, i * STEP_MILLIS, CommandCodec.read(ByteBuffer.wrap(log.get(i))), replayedEvents::add);
        }
        assertEquals(liveEvents, replayedEvents);
        assertEquals(StateCodec.hash(live), StateCodec.hash(replayed));
    }

    private static void run(Engine engine, Command command, List<byte[]> log, List<Event> events) {
        BinaryWriter out = new BinaryWriter();
        CommandCodec.write(command, out);
        log.add(out.toByteArray());
        engine.apply(engine.lastSequence() + 1, (log.size() - 1) * STEP_MILLIS, command, events::add);
    }

    private static List<Command> opening() {
        return List.of(
                new ListInstrument("AAA", "First"),
                new ListInstrument("BBB", "Second", 4, 5_000, 8 * STEP_MILLIS), // halts outside 2 to 6
                new OpenAccount(AccountKind.BOT, "a", 500, List.of(60L, 60L), 5),
                new OpenAccount(AccountKind.GUEST, "b", 300, List.of(40L), 60),
                new OpenAccount(AccountKind.BOT, "c", 100, List.of(20L, 90L), 100));
    }

    private static void assertSameTrades(ReferenceEngine reference, List<Event> events) {
        List<ReferenceEngine.Fill> trades = events.stream()
                .filter(Event.Trade.class::isInstance)
                .map(Event.Trade.class::cast)
                .map(t -> new ReferenceEngine.Fill(t.makerOrder(), t.takerOrder(), t.price(), t.quantity()))
                .toList();
        assertEquals(reference.fills, trades);
        reference.fills.clear();
        events.clear();
    }

    private static void assertSameState(ReferenceEngine reference, Engine engine) {
        // Same orders in the same positions: this is price priority and FIFO within a price.
        for (int i = 0; i < INSTRUMENTS; i++) {
            for (Side side : Side.values()) {
                assertEquals(
                        reference.resting(i, side).stream()
                                .map(o -> Tuple.of(o.id, o.account, o.price, o.remaining)).toList(),
                        engine.restingOrders(i, side).stream()
                                .map(o -> Tuple.of(o.id(), o.account(), o.price(), o.remaining())).toList());
            }
        }
        for (View.Instrument instrument : engine.instruments()) {
            long[] phase = reference.phases.get(instrument.id());
            assertEquals(phase[ReferenceEngine.ENDS], instrument.auctionEnds());
            assertEquals(phase[ReferenceEngine.REFERENCE], instrument.referencePrice());
            assertEquals(phase[ReferenceEngine.LAST], instrument.lastPrice());
        }
        assertEquals(
                List.copyOf(reference.accounts.keySet()), engine.accounts().stream().map(View.Account::id).toList());
        for (View.Account account : engine.accounts()) {
            var expected = reference.accounts.get(account.id());
            long reservedCash = reference.reservedCash(account.id());
            assertEquals(reservedCash, account.reservedCash());
            assertEquals(expected.cash - reservedCash, account.cash());
            for (int i = 0; i < INSTRUMENTS; i++) {
                long reserved = reference.reservedShares(account.id(), i);
                assertEquals(new View.Holding(expected.shares[i] - reserved, reserved), account.holdings().get(i));
            }
        }
    }

    private static void assertInvariants(Engine engine) {
        long cash = 0;
        long[] shares = new long[INSTRUMENTS];
        for (View.Account account : engine.accounts()) {
            assertTrue(account.cash() >= 0 && account.reservedCash() >= 0, "negative cash");
            cash += account.cash() + account.reservedCash();
            for (int i = 0; i < INSTRUMENTS; i++) {
                View.Holding holding = account.holdings().get(i);
                assertTrue(holding.available() >= 0 && holding.reserved() >= 0, "negative shares");
                shares[i] += holding.available() + holding.reserved();
            }
        }
        assertEquals(engine.cashIssued(), cash, "cash is conserved");

        for (int i = 0; i < INSTRUMENTS; i++) {
            assertEquals(engine.sharesIssued(i), shares[i], "shares are conserved");
            List<View.Level> bids = engine.depth(i, Side.BUY);
            List<View.Level> asks = engine.depth(i, Side.SELL);
            if (engine.instruments().get(i).auctionEnds() == 0 && !bids.isEmpty() && !asks.isEmpty()) {
                assertTrue(bids.getFirst().price() < asks.getFirst().price(), "book is crossed");
            }
            for (Side side : Side.values()) {
                List<View.OpenOrder> orders = engine.restingOrders(i, side);
                assertTrue(orders.stream().allMatch(o -> o.remaining() > 0), "empty order in book");
                for (int n = 1; n < orders.size(); n++) {
                    if (orders.get(n - 1).price() == orders.get(n).price()) {
                        assertTrue(orders.get(n - 1).id() < orders.get(n).id(), "FIFO broken");
                    }
                }
                long levelTotal = engine.depth(i, side).stream().mapToLong(View.Level::quantity).sum();
                assertEquals(orders.stream().mapToLong(View.OpenOrder::remaining).sum(), levelTotal);
            }
        }
    }

    @Provide
    Arbitrary<List<Step>> streams() {
        Arbitrary<Integer> index = Arbitraries.integers().between(0, 1000);
        Arbitrary<Step> place = Combinators.combine(
                        index,
                        Arbitraries.integers().between(0, INSTRUMENTS - 1),
                        Arbitraries.of(Side.class),
                        Arbitraries.frequency(Tuple.of(4, OrderType.LIMIT), Tuple.of(1, OrderType.MARKET)),
                        Arbitraries.longs().between(1, 8),
                        Arbitraries.longs().between(0, 20))
                .as(Step.Place::new);
        Arbitrary<Step> cancel = Combinators.combine(index, index).as(Step.Cancel::new);
        Arbitrary<Step> retry = index.map(Step.Retry::new);
        Arbitrary<Step> reuse =
                Combinators.combine(index, Arbitraries.longs().between(1, 20)).as(Step.ReuseKey::new);
        Arbitrary<Step> open = Combinators.combine(
                        Arbitraries.of(AccountKind.class),
                        Arbitraries.longs().between(0, 500),
                        Arbitraries.longs().between(0, 80),
                        Arbitraries.integers().between(1, 30))
                .as(Step.Open::new);
        Arbitrary<Step> close = index.map(Step.Close::new);
        Arbitrary<Step> reopen = Arbitraries.integers().between(0, INSTRUMENTS - 1).map(Step.Reopen::new);
        return Arbitraries.frequencyOf(
                        Tuple.of(24, place), Tuple.of(6, cancel), Tuple.of(2, retry),
                        Tuple.of(1, reuse), Tuple.of(1, open), Tuple.of(1, close), Tuple.of(4, reopen))
                .list().ofMinSize(1).ofMaxSize(300)
                // The default favours short lists, which rarely build up an interesting book.
                .withSizeDistribution(RandomDistribution.uniform());
    }
}
