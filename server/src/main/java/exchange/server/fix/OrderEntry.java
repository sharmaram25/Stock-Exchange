package exchange.server.fix;

import exchange.core.ExchangeCore;
import exchange.core.ExchangeUnavailableException;
import exchange.engine.Command;
import exchange.engine.Event;
import exchange.engine.OrderType;
import exchange.engine.Reason;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.View;
import exchange.market.Market;
import exchange.market.OrderRules;
import exchange.server.session.RateLimiter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Turns FIX orders into engine commands and engine events into execution reports, for one session. An
 * ExecID is the position in the command log, so the same execution has the same ID however often it is
 * reported.
 */
final class OrderEntry {
    private static final String NONE = "NONE";
    private static final long PATIENCE_SECONDS = 5;

    /** What is reported about one order. */
    private static final class Tracked {
        final String clOrdId;
        final int instrument;
        final Side side;
        final OrderType type;
        final long price;
        final long quantity;
        long filled;
        long value;
        /** How many of the filled shares this session saw being filled, for the average price. */
        long seen;
        /** The cancel request that is being carried out. */
        String cancelId;

        Tracked(String clOrdId, int instrument, Side side, OrderType type, long price, long quantity) {
            this.clOrdId = clOrdId;
            this.instrument = instrument;
            this.side = side;
            this.type = type;
            this.price = price;
            this.quantity = quantity;
        }
    }

    private final ExchangeCore core;
    private final RateLimiter limiter;
    private final Map<Long, Tracked> open = new HashMap<>();
    private final Map<String, Long> orderIds = new HashMap<>();
    private long account;
    /** Events up to here are already part of what {@link #begin} saw. */
    private long knownUpTo;

    OrderEntry(ExchangeCore core, RateLimiter limiter) {
        this.core = core;
        this.limiter = limiter;
    }

    private record Seen(long sequence, View.Account account) {}

    /** Returns false if the account no longer exists. */
    boolean begin(long id) {
        account = id;
        Seen seen = core.query(engine -> new Seen(engine.lastSequence(), engine.account(id))).join();
        if (seen.account() == null) {
            return false;
        }
        knownUpTo = seen.sequence();
        for (View.OpenOrder order : seen.account().openOrders()) {
            Tracked tracked = new Tracked(NONE, order.instrument(), order.side(), OrderType.LIMIT, order.price(),
                    order.quantity());
            tracked.filled = order.quantity() - order.remaining();
            open.put(order.id(), tracked);
        }
        return true;
    }

    /** One status report for each order that was already open at the logon. */
    List<FixMessage> openOrders() {
        return open.keySet().stream().sorted().map(id -> status(id, open.get(id), NONE)).toList();
    }

    List<FixMessage> receive(FixMessage message, int sequence) {
        int[] required = switch (message.type()) {
            case "D" -> new int[] {11, 55, 54, 60, 38, 40};
            case "F" -> new int[] {11, 41, 55, 54, 60};
            default -> new int[0];
        };
        for (int tag : required) {
            if (message.get(tag) == null) {
                return List.of(FixSession.reject(sequence, tag, 1, "Required tag missing"));
            }
        }
        return switch (message.type()) {
            case "D" -> place(message, sequence);
            case "F" -> cancel(message);
            default -> List.of(FixMessage.of("j").with(45, sequence).with(372, message.type()).with(380, 3)
                    .with(58, "This gateway takes new orders (D) and cancel requests (F)"));
        };
    }

    private List<FixMessage> place(FixMessage message, int sequence) {
        Side side = message.is(54, "1") ? Side.BUY : message.is(54, "2") ? Side.SELL : null;
        OrderType type = message.is(40, "1") ? OrderType.MARKET : message.is(40, "2") ? OrderType.LIMIT : null;
        if (side == null || type == null) {
            return List.of(FixSession.reject(sequence, side == null ? 54 : 40, 5, "Not supported here"));
        }
        long quantity = decimal(message.get(38), 0);
        long price = type == OrderType.MARKET ? 0 : decimal(message.get(44), 2);
        int instrument = Market.instrument(message.get(55));
        String id = message.get(11);
        if (instrument < 0) {
            return List.of(refused(message, 1, "Unknown symbol"));
        }
        String validFor = message.get(59);
        if (validFor != null && !validFor.equals("0") && !validFor.equals("1")) {
            return List.of(refused(message, 11, "Only day and good-till-cancel orders are supported"));
        }
        if (type == OrderType.LIMIT && !OrderRules.allowsPrice(instrument, price)) {
            return List.of(refused(message, 99, OrderRules.priceRange(instrument)));
        }
        if (!limiter.allow(Long.toString(account))) {
            return List.of(refused(message, 99, "You are sending orders too quickly"));
        }
        long before = core.durable().sequence();
        Result result = execute(new Command.PlaceOrder(account, key(id), instrument, side, type, price, quantity));
        if (result == null) {
            // Rejecting it would be a guess. Saying nothing makes the client ask again, which is safe.
            return List.of(FixMessage.of("j").with(45, sequence).with(372, "D").with(379, id).with(380, 4)
                    .with(58, "No answer from the exchange. Send the order again with the same ClOrdID"));
        }
        if (!result.accepted()) {
            int reason = result.reason() == Reason.KEY_REUSED ? 6 : 99;
            return List.of(refused(message, reason, OrderRules.explain(result.reason())));
        }
        Tracked order = new Tracked(id, instrument, side, type, price, quantity);
        orderIds.put(id, result.sequence());
        if (result.sequence() > before) {
            open.put(result.sequence(), order);
            return List.of(); // its events are on their way and become the reports
        }
        return List.of(repeated(result, order));
    }

    /**
     * The answer to an order that was sent before. Whether it is still open is taken from the engine as it
     * is now; if it is, later reports carry this ClOrdID again.
     */
    private FixMessage repeated(Result result, Tracked order) {
        View.OpenOrder now = core.query(engine -> {
            View.Account owner = engine.account(account);
            return owner == null ? null : owner.openOrders().stream()
                    .filter(candidate -> candidate.id() == result.sequence()).findFirst().orElse(null);
        }).join();
        long id = result.sequence();
        order.filled = order.seen = result.filledQuantity();
        order.value = result.filledValue();
        if (now == null) {
            return report(id + "-S", "I", result.restingQuantity() > 0 ? "3" : closedStatus(order), id, order, 0)
                    .with(97, "Y").with(58, "Sent before. These were its immediate fills; it is no longer open");
        }
        Tracked known = open.get(id);
        if (known != null) {
            order.filled = known.filled;
            order.seen = known.seen;
            order.value = known.value;
        }
        open.put(id, order);
        return status(id, order, id + "-S").with(97, "Y").with(58, "Sent before");
    }

    private List<FixMessage> cancel(FixMessage message) {
        String original = message.get(41);
        Long id = orderIds.get(original);
        if (message.get(37) != null) {
            id = decimal(message.get(37), 0);
        }
        if (id == null) {
            return List.of(cancelRefused(message, NONE, "Unknown OrigClOrdID. OrderID also works"));
        }
        if (!limiter.allow(Long.toString(account))) {
            return List.of(cancelRefused(message, id.toString(), "You are sending requests too quickly"));
        }
        Tracked order = open.get(id);
        Result result = execute(new Command.CancelOrder(account, key(message.get(11)), id));
        if (result == null) {
            return List.of(cancelRefused(message, id.toString(), "No answer. Send it again with the same ClOrdID"));
        }
        if (!result.accepted()) {
            return List.of(cancelRefused(message, id.toString(), OrderRules.explain(result.reason())));
        }
        if (order != null) {
            order.cancelId = message.get(11); // the event is on its way
        }
        return List.of();
    }

    /** Null if it is unknown whether the command ran. */
    private Result execute(Command command) {
        try {
            return core.submit(command).get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (ExchangeUnavailableException | ExecutionException | TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Reports whatever one command did to this account's orders. */
    List<FixMessage> reports(long sequence, long timestamp, List<Event> events) {
        if (sequence <= knownUpTo) {
            return List.of();
        }
        List<FixMessage> reports = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            String execution = sequence + "-" + i;
            FixMessage report = switch (events.get(i)) {
                case Event.OrderAccepted accepted when accepted.account() == account -> {
                    // Unknown here if it was placed on the trading screen, by the same guest.
                    Tracked order = open.computeIfAbsent(accepted.order(), id -> new Tracked(NONE,
                            accepted.instrument(), accepted.side(), accepted.type(), accepted.price(), accepted.quantity()));
                    yield report(execution, "0", "0", accepted.order(), order, order.quantity);
                }
                case Event.Trade trade when trade.makerAccount() == account ->
                        filled(execution, trade.makerOrder(), trade);
                case Event.Trade trade when trade.takerAccount() == account ->
                        filled(execution, trade.takerOrder(), trade);
                case Event.OrderCancelled cancelled when cancelled.account() == account ->
                        cancelled(execution, cancelled);
                default -> null;
            };
            if (report != null) {
                reports.add(report.with(60, FixSession.time(timestamp)));
            }
        }
        return reports;
    }

    private FixMessage filled(String execution, long id, Event.Trade trade) {
        Tracked order = open.get(id);
        if (order == null) {
            return null;
        }
        order.filled += trade.quantity();
        order.seen += trade.quantity();
        order.value += trade.price() * trade.quantity();
        long left = order.quantity - order.filled;
        if (left == 0) {
            open.remove(id);
        }
        return report(execution, "F", left == 0 ? "2" : "1", id, order, left)
                .with(31, money(trade.price())).with(32, trade.quantity());
    }

    private FixMessage cancelled(String execution, Event.OrderCancelled cancelled) {
        Tracked order = open.remove(cancelled.order());
        if (order == null) {
            return null;
        }
        FixMessage report = report(execution, "4", "4", cancelled.order(), order, 0);
        return cancelled.reason() == Reason.REQUESTED ? report : report.with(58, cancelled.reason().name());
    }

    private FixMessage status(long id, Tracked order, String execution) {
        String name = execution.equals(NONE) ? id + "-S" : execution;
        return report(name, "I", order.filled > 0 ? "1" : "0", id, order, order.quantity - order.filled);
    }

    private static String closedStatus(Tracked order) {
        return order.filled == order.quantity ? "2" : "4";
    }

    private static FixMessage report(String execution, String kind, String status, long id, Tracked order, long left) {
        FixMessage report = FixMessage.of("8").with(37, id);
        if (order.cancelId != null && kind.equals("4")) {
            report.with(11, order.cancelId).with(41, order.clOrdId);
        } else {
            report.with(11, order.clOrdId);
        }
        report.with(17, execution).with(150, kind).with(39, status)
                .with(55, Market.LISTINGS.get(order.instrument).symbol())
                .with(54, order.side == Side.BUY ? 1 : 2).with(38, order.quantity)
                .with(40, order.type == OrderType.MARKET ? 1 : 2);
        if (order.type == OrderType.LIMIT) {
            report.with(44, money(order.price));
        }
        return report.with(151, left).with(14, order.filled).with(6, average(order));
    }

    private static FixMessage refused(FixMessage order, int reason, String text) {
        return FixMessage.of("8").with(37, NONE).with(11, order.get(11)).with(17, "R-" + order.get(34)).with(150, "8")
                .with(39, "8").with(55, order.get(55)).with(54, order.get(54)).with(38, order.get(38))
                .with(151, 0).with(14, 0).with(6, 0).with(103, reason).with(58, text);
    }

    private static FixMessage cancelRefused(FixMessage request, String id, String text) {
        return FixMessage.of("9").with(37, id).with(11, request.get(11)).with(41, request.get(41)).with(39, "8")
                .with(434, 1).with(102, 1).with(58, text);
    }

    /** A UUID is used as it is, so an order can be repeated over REST. Other IDs are hashed into one. */
    static UUID key(String clOrdId) {
        try {
            UUID key = UUID.fromString(clOrdId);
            if (key.toString().equalsIgnoreCase(clOrdId)) {
                return key;
            }
        } catch (IllegalArgumentException e) {
            // An ordinary ID.
        }
        return UUID.nameUUIDFromBytes(clOrdId.getBytes(StandardCharsets.UTF_8));
    }

    /** The number in units of 10^-places, or 0, which every order check refuses, if it is not one exactly. */
    private static long decimal(String text, int places) {
        try {
            return text == null || text.length() > 18 ? 0 : new BigDecimal(text).movePointRight(places).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return 0;
        }
    }

    private static String money(long ticks) {
        return BigDecimal.valueOf(ticks, 2).toPlainString();
    }

    private static String average(Tracked order) {
        return order.seen == 0 ? "0"
                : BigDecimal.valueOf(order.value, 2)
                        .divide(BigDecimal.valueOf(order.seen), 4, RoundingMode.HALF_UP).toPlainString();
    }
}
