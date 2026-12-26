package exchange.browser;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.OrderType;
import exchange.engine.Reason;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import exchange.engine.View;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import exchange.log.LogRecords;
import exchange.log.LogSource;
import exchange.log.TimeMachine;
import exchange.market.Market;
import exchange.market.MarketView;
import exchange.market.Messages;
import exchange.market.OrderRules;
import exchange.market.Rewind;
import exchange.market.Strategy;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * A whole exchange for one person: the same engine, log format, bots and messages as the server, without
 * threads, network or database. Commands are appended and flushed before they are applied, as on the
 * server, so this can be killed at any moment too.
 */
final class LocalExchange {
    /** Where the log lives. */
    interface Storage extends LogSource {
        long size() throws IOException;

        void append(ByteBuffer bytes) throws IOException;

        void truncate(long size) throws IOException;

        void flush() throws IOException;
    }

    private static final long GUEST_CASH = 10_000_000;
    private static final long GUEST_SHARES = 100;
    private static final int GUEST_COMMANDS = 5_000;
    private static final long GUEST_LIFETIME_MILLIS = 7L * 24 * 60 * 60 * 1_000;
    private static final long PAST_MILLIS = 40 * 60 * 1_000;
    private static final long PAST_STEP_MILLIS = 1_500;

    private final Storage storage;
    private final String processId;
    private final LongSupplier clock;
    private final Consumer<String> page;
    private final Random random;
    private final Strategy strategy;
    private final Engine engine = new Engine();
    private final History history = new History();
    private final LogRecords records = new LogRecords();
    private final DataDirectory.Report recovery;
    private final List<Long> bots;

    private MarketView view;
    private TimeMachine timeMachine;
    private long guest = -1;
    private long sentSequence;
    private boolean connected;
    /** While making up a past, nobody has been answered yet, so one flush at the end is enough. */
    private boolean inventing;

    /** @param page receives what the server would send over its WebSocket */
    LocalExchange(Storage storage, String processId, LongSupplier clock, Consumer<String> page, Random random)
            throws IOException {
        this.storage = storage;
        this.processId = processId;
        this.clock = clock;
        this.page = page;
        this.random = random;
        this.strategy = new Strategy(random);
        this.recovery = recover();

        List<Command> opening = Market.opening(engine.instruments(), engine.accounts());
        long now = clock.getAsLong();
        boolean fresh = engine.lastSequence() == 0;
        inventing = fresh;
        execute(fresh ? now - PAST_MILLIS : now, opening);
        this.bots = Market.botIds(engine.accounts());
        if (fresh) {
            inventPast(now);
            storage.flush();
            inventing = false;
        }
        for (int i = 0; i < Market.LISTINGS.size(); i++) {
            strategy.startAt(i, middle(i));
        }
        for (View.Account account : engine.accounts()) {
            if (account.kind() == AccountKind.GUEST) {
                guest = account.id();
            }
        }
        this.view = new MarketView(MarketView.Seed.of(engine), null);
    }

    private DataDirectory.Report recover() throws IOException {
        long started = System.nanoTime();
        if (storage.size() < LogRecords.fileHeader().remaining()) {
            storage.truncate(0);
            storage.append(LogRecords.fileHeader());
            storage.flush();
        }
        LogReader reader = LogReader.over(storage, 0, 0);
        while (reader.next()) {
            List<Event> events = new ArrayList<>();
            engine.apply(reader.sequence(), reader.timestamp(), reader.command(), events::add);
            history.add(reader.timestamp(), events);
        }
        if (reader.incompleteBytes() > 0) {
            storage.truncate(reader.offset());
            storage.flush();
        }
        double millis = (System.nanoTime() - started) / 1e6;
        return new DataDirectory.Report(0, engine.lastSequence(), engine.lastSequence(), reader.incompleteBytes(),
                reader.offset(), millis, StateCodec.hash(engine));
    }

    /** Lets the bots trade through a stretch of simulated time, so a first visit starts with a chart. */
    private void inventPast(long now) throws IOException {
        for (int i = 0; i < Market.LISTINGS.size(); i++) {
            strategy.startAt(i, Market.LISTINGS.get(i).openingPrice());
            execute(now - PAST_MILLIS, quote(0, i, 1));
            execute(now - PAST_MILLIS, quote(1, i, 2));
        }
        for (long time = now - PAST_MILLIS; time < now; time += PAST_STEP_MILLIS) {
            botRound(time);
        }
    }

    // ---------------------------------------------------------------- commands

    /** Append, flush, and only then apply: the same order as on the server. */
    private List<Result> execute(long time, List<Command> commands) throws IOException {
        if (commands.isEmpty()) {
            return List.of();
        }
        long timestamp = Math.max(time, engine.lastTimestamp());
        long sequence = engine.lastSequence();
        for (Command command : commands) {
            records.append(++sequence, timestamp, command);
        }
        storage.append(records.bytes());
        records.clear();
        if (!inventing) {
            storage.flush();
        }

        List<Result> results = new ArrayList<>();
        for (Command command : commands) {
            List<Event> events = new ArrayList<>();
            results.add(engine.apply(engine.lastSequence() + 1, timestamp, command, events::add));
            history.add(timestamp, events);
            if (view != null) {
                view.apply(engine.lastSequence(), timestamp, events);
            }
        }
        return results;
    }

    private void botRound(long time) throws IOException {
        execute(time, Market.dueToReopen(engine.instruments(), time));
        int instrument = random.nextInt(Market.LISTINGS.size());
        strategy.wander(instrument);
        execute(time, quote(random.nextInt(2), instrument, 1 + random.nextInt(2)));
        int target = random.nextInt(Market.LISTINGS.size());
        execute(time, List.of(strategy.take(bots.get(2), target, middle(target))));
    }

    private List<Command> quote(int bot, int instrument, int spread) {
        long id = bots.get(bot);
        return strategy.quote(id, instrument, spread, engine.account(id).openOrders());
    }

    private double middle(int instrument) {
        List<View.Level> bids = engine.depth(instrument, Side.BUY);
        List<View.Level> asks = engine.depth(instrument, Side.SELL);
        if (bids.isEmpty() || asks.isEmpty()) {
            long last = engine.instruments().get(instrument).lastPrice();
            return last > 0 ? last : Market.LISTINGS.get(instrument).openingPrice();
        }
        return (bids.getFirst().price() + asks.getFirst().price()) / 2.0;
    }

    /** One round of bot trading. Called on a timer. */
    void tick() throws IOException {
        long now = clock.getAsLong();
        if (guest >= 0 && expiresAt() <= now) {
            execute(now, List.of(new Command.CloseAccount(guest)));
        }
        botRound(now);
        publish();
    }

    // ---------------------------------------------------------------- live messages

    /** Sends a snapshot: for a new screen, or after a gap. */
    void connect() {
        connected = true;
        takeChanges();
        page.accept(Json.of(new Messages.Snapshot(
                "snapshot", sentSequence, processId, 0, 0, recovery, view.books(), view.recentTrades())));
        if (guest >= 0) {
            sendAccount();
        }
    }

    private void publish() {
        if (!connected) {
            return;
        }
        long previous = sentSequence;
        Messages.Update update = view.takeUpdate(previous);
        sentSequence = view.sequence();
        page.accept(sentSequence > previous
                ? Json.of(update)
                : Json.of(new Messages.Heartbeat("heartbeat", sentSequence)));
        for (long id : view.takeChangedAccounts()) {
            if (id == guest) {
                sendAccount();
            } else {
                view.forgetFills(id);
            }
        }
    }

    private void takeChanges() {
        view.takeUpdate(sentSequence);
        view.takeChangedAccounts();
        sentSequence = view.sequence();
    }

    private void sendAccount() {
        Messages.Account account = view.takeAccount(guest);
        if (account == null) {
            guest = -1;
            page.accept(Json.of(new Messages.AccountClosed("accountClosed")));
        } else {
            page.accept(Json.of(account));
        }
    }

    // ---------------------------------------------------------------- requests, with the server's answers

    String session() {
        return guest < 0 ? reply(204, "null") : reply(200, describeSession());
    }

    String join() throws IOException {
        if (guest < 0) {
            guest = execute(clock.getAsLong(), List.of(new Command.OpenAccount(
                    AccountKind.GUEST, "guest", GUEST_CASH,
                    Collections.nCopies(Market.LISTINGS.size(), GUEST_SHARES), GUEST_COMMANDS))).getFirst().sequence();
            publish();
        }
        return reply(200, describeSession());
    }

    String place(String key, String symbol, String side, String type, long price, long quantity) throws IOException {
        int instrument = Market.instrument(symbol);
        if (instrument < 0) {
            return problem(400, "MALFORMED_REQUEST", "Choose a listed symbol, side and type.");
        }
        OrderType orderType = OrderType.valueOf(type);
        if (orderType == OrderType.LIMIT && !OrderRules.allowsPrice(instrument, price)) {
            return problem(422, "PRICE_OUT_OF_RANGE", OrderRules.priceRange(instrument));
        }
        return trade(new Command.PlaceOrder(
                guest, UUID.fromString(key), instrument, Side.valueOf(side), orderType, price, quantity));
    }

    String cancel(String key, long order) throws IOException {
        return trade(new Command.CancelOrder(guest, UUID.fromString(key), order));
    }

    private String trade(Command.Trader command) throws IOException {
        if (guest < 0) {
            return problem(401, "NO_SESSION", "Your guest session has ended. Start a new one to keep trading.");
        }
        Result result = execute(clock.getAsLong(), List.of(command)).getFirst();
        publish();
        if (!result.accepted()) {
            return problem(result.reason() == Reason.UNKNOWN_ORDER ? 404 : 422,
                    result.reason().name(), OrderRules.explain(result.reason()));
        }
        return reply(200, Json.object().put("orderId", result.sequence())
                .put("filledQuantity", result.filledQuantity()).put("filledValue", result.filledValue())
                .put("restingQuantity", result.restingQuantity()).put("reason", result.reason()).end());
    }

    String orders() {
        return reply(200, history.orders());
    }

    String candles(String symbol, int seconds) {
        return reply(200, history.candles(Market.instrument(symbol), seconds, clock.getAsLong()));
    }

    String system() {
        return reply(200, Json.object().put("processId", processId).raw("recovery", Json.of(recovery))
                .put("sequence", engine.lastSequence()).put("projectedSequence", engine.lastSequence())
                .put("queued", 0).put("viewers", 1).put("crashAvailableAt", 0).end());
    }

    /** The exchange just after any command since the log began. */
    String moment(long sequence, int instrument) throws IOException {
        if (timeMachine == null) {
            timeMachine = new TimeMachine(() -> storage);
        }
        long latest = engine.lastSequence();
        long wanted = Math.max(0, Math.min(latest, sequence));
        return reply(200, Json.of(Rewind.describe(
                timeMachine.at(wanted, storage.size()), instrument, guest, timeMachine.earliest(), latest)));
    }

    /** Announces the state hash. The page then kills this thread without any further warning. */
    void announceCrash() {
        publish();
        page.accept(Json.of(new Messages.Crashing("crashing", engine.lastSequence(), StateCodec.hash(engine))));
    }

    private long expiresAt() {
        return engine.account(guest).openedAt() + GUEST_LIFETIME_MILLIS;
    }

    private String describeSession() {
        return Json.object().put("account", guest).put("expiresAt", expiresAt())
                .put("cash", GUEST_CASH).put("shares", GUEST_SHARES).end();
    }

    private static String problem(int status, String code, String message) {
        return reply(status, Json.object().put("code", code).put("message", message).end());
    }

    private static String reply(int status, String body) {
        return Json.object().put("status", status).raw("body", body).end();
    }
}
