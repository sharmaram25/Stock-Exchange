package exchange.browser;

import exchange.core.ClusterStatus;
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
import exchange.log.LogEnd;
import exchange.log.LogStore;
import exchange.log.Position;
import exchange.log.TimeMachine;
import exchange.log.VoteStore;
import exchange.market.Market;
import exchange.market.MarketView;
import exchange.market.Messages;
import exchange.market.OrderRules;
import exchange.market.Rewind;
import exchange.market.Strategy;
import exchange.raft.Message;
import exchange.raft.Raft;
import exchange.raft.Replica;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One machine of an exchange for one person: the same engine, consensus, log format, bots and messages as
 * the server, without threads, sockets or a database. Whichever machine leads serves the page. Like the
 * server it can be killed at any moment.
 */
final class LocalExchange {
    /** The page that this machine serves. */
    interface Page {
        /** What the server would send over its WebSocket. */
        void message(String json);

        /** The answer to a request that had to wait until its command was final. */
        void reply(int request, String json);

        /** Something about this machine or its view of the others has changed. */
        void status(String json);
    }

    private record Planned(long time, Command command) {}

    private static final long GUEST_CASH = 10_000_000;
    private static final long GUEST_SHARES = 100;
    private static final int GUEST_COMMANDS = 5_000;
    private static final long GUEST_LIFETIME_MILLIS = 7L * 24 * 60 * 60 * 1_000;
    private static final long PAST_MILLIS = 40 * 60 * 1_000;
    private static final long PAST_STEP_MILLIS = 1_500;
    private static final long PAST_GAP_MILLIS = 10_000;

    private final int self;
    private final LogStore log;
    private final String processId;
    private final LongSupplier clock;
    private final LongSupplier timer;
    private final Page page;
    private final Random random;
    private final Strategy strategy;
    private final History history = new History();
    private final Replica replica;
    private final Engine engine;
    /** What was found on disk, and how long it took to read it and to apply it again. */
    private final LogEnd found;
    private long recoveryNanos;
    private DataDirectory.Report recovery;

    /** Whether this machine leads and its market is open. The fields below only matter then. */
    private boolean open;
    private List<Long> bots;
    private MarketView view;
    private long guest = -1;
    private long sentSequence;
    private boolean connected;
    private boolean quiet;

    private TimeMachine timeMachine;
    private String lastStatus = "";

    /**
     * @param settings who the other machines are, or {@link Raft.Settings#ALONE}
     * @param clock    the time of day
     * @param timer    milliseconds that never jump
     */
    LocalExchange(Raft.Settings settings, LogStore log, VoteStore votes, Raft.Network network, String processId,
            LongSupplier clock, LongSupplier timer, Page page, Random random) throws IOException {
        this.self = settings.others().isEmpty() ? 0 : settings.self();
        this.log = log;
        this.processId = processId;
        this.clock = clock;
        this.timer = timer;
        this.page = page;
        this.random = random;
        this.strategy = new Strategy(random);
        this.engine = new Engine();

        long started = System.nanoTime();
        this.found = LogEnd.find(log);
        long start = Position.START.offset();
        Raft raft = new Raft(settings, log, found.position(), found.terms(), start, found.latestTime(), votes,
                network, random, timer.getAsLong());
        this.replica = new Replica(raft, engine, log, Position.START, (sequence, timestamp, events) -> {
            history.add(timestamp, events);
            if (view != null) {
                view.apply(sequence, timestamp, events);
                quiet = false;
            }
        });
        recoveryNanos = System.nanoTime() - started;
        do {
            settle();
        } while (replica.isBehind());
    }

    // ---------------------------------------------------------------- the machine

    /** To be called often, whether or not anything happened. */
    void wake() throws IOException {
        replica.tick(timer.getAsLong());
        settle();
    }

    /** Tries to become the leader at once, which saves the wait when all machines have just started. */
    void stand() throws IOException {
        replica.raft().stand(timer.getAsLong());
        settle();
    }

    /** A message from another machine. */
    void receive(byte[] message) throws IOException {
        replica.receive(Message.decode(message), timer.getAsLong());
        settle();
    }

    /** Whether {@link #wake} should be called again at once, because there is a lot to catch up with. */
    boolean isBehind() {
        return replica.isBehind();
    }

    /** Applies what became final, and opens or closes the market when the leadership changes. */
    private void settle() throws IOException {
        long started = System.nanoTime();
        replica.flush(timer.getAsLong());
        if (recovery == null) {
            recoveryNanos += System.nanoTime() - started;
            boolean complete = replica.leads() || replica.applied().offset() >= found.position().offset();
            if (complete && !replica.isBehind()) {
                recovery = new DataDirectory.Report(0, engine.lastSequence(), engine.lastSequence(),
                        found.incompleteBytes(), replica.applied().offset(), recoveryNanos / 1e6,
                        StateCodec.hash(engine));
            }
        }
        if (!replica.leads()) {
            open = false;
            connected = false;
            view = null;
        } else if (!open && replica.waiting() == 0 && !replica.isBehind()) {
            openMarket();
        }
        publish();
        String status = Json.of(status());
        if (!status.equals(lastStatus)) {
            lastStatus = status;
            page.status(status);
        }
    }

    private ClusterStatus status() {
        ClusterStatus status = ClusterStatus.of(self, replica, timer.getAsLong());
        return new ClusterStatus(status.self(), status.role(), open, status.term(), status.leader(),
                status.logBytes(), status.sequence(), status.others());
    }

    private void propose(long time, Command command, Consumer<Result> answered, Runnable lost) {
        replica.propose(time, command, new Replica.Answer() {
            @Override
            public void result(Result result) {
                answered.accept(result);
            }

            @Override
            public void unknown() {
                lost.run();
            }
        });
    }

    private void propose(long time, Command command) {
        propose(time, command, result -> {}, () -> {});
    }

    // ---------------------------------------------------------------- the market

    /** Prepares what is missing, which takes a round of agreement each time, and then opens. */
    private void openMarket() throws IOException {
        long now = clock.getAsLong();
        guest = findGuest();
        List<Command> missing = Market.opening(engine.instruments(), engine.accounts());
        boolean fresh = engine.lastTimestamp() == 0;
        missing.forEach(command -> propose(fresh ? now - PAST_MILLIS : now, command));
        if (missing.isEmpty()) {
            bots = Market.botIds(engine.accounts());
            if (guest < 0 && now - engine.lastTimestamp() > PAST_GAP_MILLIS) {
                inventPast(now).forEach(planned -> propose(planned.time(), planned.command()));
            }
        }
        if (replica.waiting() > 0) {
            replica.flush(timer.getAsLong());
            return;
        }
        for (int i = 0; i < Market.LISTINGS.size(); i++) {
            strategy.startAt(i, middle(engine, i));
        }
        view = new MarketView(MarketView.Seed.of(engine), null);
        open = true;
    }

    private long findGuest() {
        long found = -1;
        for (View.Account account : engine.accounts()) {
            if (account.kind() == AccountKind.GUEST) {
                found = account.id();
            }
        }
        return found;
    }

    /**
     * Lets the bots trade through a stretch of simulated time, so that a first visit starts with a chart. A
     * copy of the engine works out what would happen, and the commands then go through the log like any other.
     */
    private List<Planned> inventPast(long now) {
        Engine copy = StateCodec.read(StateCodec.write(engine));
        List<Planned> past = new ArrayList<>();
        long start = Math.max(engine.lastTimestamp(), now - PAST_MILLIS);
        for (int i = 0; i < Market.LISTINGS.size(); i++) {
            strategy.startAt(i, middle(copy, i));
            plan(copy, past, start, quote(copy, 0, i, 1));
            plan(copy, past, start, quote(copy, 1, i, 2));
        }
        for (long time = start; time < now; time += PAST_STEP_MILLIS) {
            plan(copy, past, time, botRound(copy, time));
        }
        return past;
    }

    private static void plan(Engine copy, List<Planned> past, long time, List<Command> commands) {
        for (Command command : commands) {
            copy.apply(copy.lastSequence() + 1, Math.max(time, copy.lastTimestamp()), command, event -> {});
            past.add(new Planned(time, command));
        }
    }

    /** One round of bot trading. To be called on a timer; does nothing unless this machine leads. */
    void trade() throws IOException {
        if (!open) {
            return;
        }
        long now = clock.getAsLong();
        if (replica.waiting() == 0) { // else the others are slow, and the bots can wait
            if (guest >= 0 && expiresAt() <= now) {
                propose(now, new Command.CloseAccount(guest));
            }
            botRound(engine, now).forEach(command -> propose(now, command));
        }
        settle();
        if (connected && quiet) {
            page.message(Json.of(new Messages.Heartbeat("heartbeat", sentSequence)));
        }
        quiet = true;
    }

    private List<Command> botRound(Engine state, long time) {
        List<Command> commands = new ArrayList<>(Market.dueToReopen(state.instruments(), time));
        int instrument = random.nextInt(Market.LISTINGS.size());
        strategy.wander(instrument);
        commands.addAll(quote(state, random.nextInt(2), instrument, 1 + random.nextInt(2)));
        int target = random.nextInt(Market.LISTINGS.size());
        commands.add(strategy.take(bots.get(2), target, middle(state, target)));
        return commands;
    }

    private List<Command> quote(Engine state, int bot, int instrument, int spread) {
        long id = bots.get(bot);
        return strategy.quote(id, instrument, spread, state.account(id).openOrders());
    }

    private static double middle(Engine state, int instrument) {
        List<View.Level> bids = state.depth(instrument, Side.BUY);
        List<View.Level> asks = state.depth(instrument, Side.SELL);
        if (bids.isEmpty() || asks.isEmpty()) {
            long last = state.instruments().get(instrument).lastPrice();
            return last > 0 ? last : Market.LISTINGS.get(instrument).openingPrice();
        }
        return (bids.getFirst().price() + asks.getFirst().price()) / 2.0;
    }

    // ---------------------------------------------------------------- live messages

    /** Sends a snapshot: for a new screen, or after a gap. */
    void connect() {
        if (!open) {
            return;
        }
        connected = true;
        view.takeUpdate(sentSequence);
        view.takeChangedAccounts();
        sentSequence = view.sequence();
        page.message(Json.of(new Messages.Snapshot("snapshot", sentSequence, processId, self, replica.raft().term(),
                recovery, view.books(), view.recentTrades())));
        if (guest >= 0) {
            sendAccount();
        }
    }

    /** Sends whatever has changed. */
    private void publish() {
        if (!connected || view.sequence() == sentSequence) {
            return;
        }
        Messages.Update update = view.takeUpdate(sentSequence);
        sentSequence = view.sequence();
        page.message(Json.of(update));
        for (long id : view.takeChangedAccounts()) {
            if (id == guest) {
                sendAccount();
            } else {
                view.forgetFills(id);
            }
        }
    }

    private void sendAccount() {
        Messages.Account account = view.takeAccount(guest);
        if (account == null) {
            guest = -1;
            page.message(Json.of(new Messages.AccountClosed("accountClosed")));
        } else {
            page.message(Json.of(account));
        }
    }

    // ---------------------------------------------------------------- requests, with the server's answers

    String session() {
        return !open ? notLeading() : guest < 0 ? reply(204, "null") : reply(200, describeSession());
    }

    /** Answers by {@link Page#reply}, like all requests that change something. */
    void join(int request) throws IOException {
        if (!open) {
            page.reply(request, notLeading());
        } else if (guest >= 0) {
            page.reply(request, reply(200, describeSession()));
        } else {
            propose(clock.getAsLong(), new Command.OpenAccount(AccountKind.GUEST, "guest", GUEST_CASH,
                    Collections.nCopies(Market.LISTINGS.size(), GUEST_SHARES), GUEST_COMMANDS), result -> {
                        guest = result.sequence();
                        page.reply(request, reply(200, describeSession()));
                    }, () -> page.reply(request, unknown()));
            settle();
        }
    }

    void place(int request, String key, String symbol, String side, String type, long price, long quantity)
            throws IOException {
        int instrument = Market.instrument(symbol);
        if (instrument < 0) {
            page.reply(request, problem(400, "MALFORMED_REQUEST", "Choose a listed symbol, side and type."));
            return;
        }
        OrderType orderType = OrderType.valueOf(type);
        if (orderType == OrderType.LIMIT && !OrderRules.allowsPrice(instrument, price)) {
            page.reply(request, problem(422, "PRICE_OUT_OF_RANGE", OrderRules.priceRange(instrument)));
            return;
        }
        order(request, new Command.PlaceOrder(
                guest, UUID.fromString(key), instrument, Side.valueOf(side), orderType, price, quantity));
    }

    void cancel(int request, String key, long order) throws IOException {
        order(request, new Command.CancelOrder(guest, UUID.fromString(key), order));
    }

    private void order(int request, Command.Trader command) throws IOException {
        if (!open) {
            page.reply(request, notLeading());
        } else if (guest < 0) {
            page.reply(request, problem(401, "NO_SESSION",
                    "Your guest session has ended. Start a new one to keep trading."));
        } else {
            propose(clock.getAsLong(), command, result -> page.reply(request, describe(result)),
                    () -> page.reply(request, unknown()));
            settle();
        }
    }

    private static String describe(Result result) {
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
        return !open ? notLeading() : reply(200, Json.object().put("processId", processId)
                .raw("recovery", Json.of(recovery))
                .put("sequence", engine.lastSequence()).put("projectedSequence", engine.lastSequence())
                .put("queued", replica.waiting()).put("viewers", 1)
                .raw("cluster", self == 0 ? "null" : Json.of(status())).put("crashAvailableAt", 0).end());
    }

    /** The exchange just after any command since the log began. Every machine can tell, not only the leader. */
    String moment(long sequence, int instrument) throws IOException {
        if (timeMachine == null) {
            timeMachine = new TimeMachine(() -> log);
        }
        long latest = engine.lastSequence();
        long wanted = Math.max(0, Math.min(latest, sequence));
        return reply(200, Json.of(Rewind.describe(timeMachine.at(wanted, replica.applied().offset()), instrument,
                findGuest(), timeMachine.earliest(), latest)));
    }

    /** Announces the state hash. The page then kills this machine without any further warning. */
    void announceCrash() {
        publish();
        page.message(Json.of(new Messages.Crashing("crashing", engine.lastSequence(), StateCodec.hash(engine))));
    }

    private long expiresAt() {
        return engine.account(guest).openedAt() + GUEST_LIFETIME_MILLIS;
    }

    private String describeSession() {
        return Json.object().put("account", guest).put("expiresAt", expiresAt())
                .put("cash", GUEST_CASH).put("shares", GUEST_SHARES).end();
    }

    private static String notLeading() {
        return problem(503, "NOT_LEADER", "Another machine is leading the exchange. Please try again.");
    }

    private static String unknown() {
        return problem(503, "UNAVAILABLE", "This machine stopped being the leader. Please try again.");
    }

    private static String problem(int status, String code, String message) {
        return reply(status, Json.object().put("code", code).put("message", message).end());
    }

    private static String reply(int status, String body) {
        return Json.object().put("status", status).raw("body", body).end();
    }
}
