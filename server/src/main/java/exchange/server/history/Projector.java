package exchange.server.history;

import exchange.core.ExchangeCore;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.log.LogReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fills PostgreSQL by following the command log with an engine of its own. The database row
 * {@code projection} records how far it got and changes in the same transaction as the data, so every
 * command is counted exactly once. Whatever goes wrong, the cure is the same: start again from what the
 * database says. That one path covers normal running, catching up and rebuilding from nothing.
 *
 * <p>In a cluster only the leader does this. For a moment two machines may believe they lead, which is
 * harmless: both only save final commands, and the second one to save a command finds {@code projection}
 * changed and starts again.
 */
@Component
public class Projector implements SmartLifecycle {
    static final long CANDLE_MILLIS = 5_000;
    private static final int MAX_COMMANDS_PER_TRANSACTION = 1_000;
    private static final long FOLLOWER_PAUSE_MILLIS = 1_000;
    private static final Logger log = LoggerFactory.getLogger(Projector.class);

    private final ExchangeCore core;
    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private final NamedParameterJdbcTemplate batch;
    private final TransactionTemplate transaction;

    private volatile boolean running;
    private volatile long projected = -1;
    private Thread thread;

    Projector(ExchangeCore core, DataSource dataSource, JdbcClient jdbc, NamedParameterJdbcTemplate batch,
            TransactionTemplate transaction) {
        this.core = core;
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.batch = batch;
        this.transaction = transaction;
    }

    /** Everything up to this sequence is in PostgreSQL; -1 until the database has been reached. */
    public long projectedSequence() {
        return projected;
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofPlatform().name("exchange-projector").daemon().start(this::run);
    }

    @Override
    public void stop() {
        running = false;
        thread.interrupt();
        try {
            thread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void run() {
        boolean failing = false;
        while (running) {
            try {
                if (core.leads()) {
                    follow();
                } else {
                    keepUp();
                }
                failing = false;
            } catch (IOException | RuntimeException e) {
                if (!failing) {
                    log.warn("History is behind and will catch up once this is resolved: {}", e.toString());
                }
                failing = true;
                sleep(1_000);
            }
        }
    }

    /** On a machine that does not lead: remembers how far history got, to keep the snapshot it would need. */
    private void keepUp() {
        projected = jdbc.sql("SELECT last_sequence FROM projection").query(Long.class).optional().orElse(0L);
        core.readerReached(projected);
        for (long waited = 0; waited < FOLLOWER_PAUSE_MILLIS && running && !core.leads(); waited += 20) {
            sleep(20);
        }
    }

    private void follow() throws IOException {
        Flyway.configure().dataSource(dataSource).load().migrate();
        long done = startingPoint();
        projected = done;
        core.readerReached(done);

        var snapshot = core.data().snapshots().latest(done);
        Engine engine = snapshot.isPresent() ? snapshot.get().engine() : new Engine();
        try (LogReader reader = snapshot.isPresent()
                ? LogReader.openAt(core.data().logFile(), snapshot.get().logOffset(), engine.lastSequence())
                : LogReader.open(core.data().logFile())) {
            while (running && core.leads()) {
                reader.limit(core.durable().offset());
                Changes changes = new Changes();
                int commands = 0;
                while (commands < MAX_COMMANDS_PER_TRANSACTION && reader.next()) {
                    long sequence = reader.sequence();
                    long time = reader.timestamp();
                    Command command = reader.command();
                    if (sequence <= done) {
                        engine.apply(sequence, time, command, event -> {});
                    } else {
                        engine.apply(sequence, time, command, event -> changes.add(sequence, time, event, engine));
                        commands++;
                    }
                }
                if (commands > 0) {
                    long from = done;
                    long to = reader.sequence();
                    transaction.executeWithoutResult(status -> save(changes, from, to));
                    done = to;
                    projected = done;
                    core.readerReached(done);
                } else {
                    sleep(20);
                }
            }
        }
    }

    /**
     * The last projected sequence. Clears the tables first if they were filled from a different log. Logs are
     * told apart by when their first command was sent. The record that begins a cluster's log has no time.
     */
    private long startingPoint() throws IOException {
        OptionalLong logId = OptionalLong.empty();
        try (LogReader reader = LogReader.open(core.data().logFile())) {
            reader.limit(core.durable().offset());
            while (logId.isEmpty() && reader.next()) {
                logId = reader.timestamp() > 0 ? OptionalLong.of(reader.timestamp()) : OptionalLong.empty();
            }
        }
        long id = logId.orElseThrow(() -> new IllegalStateException("The command log is still empty"));
        record Progress(long logId, long lastSequence) {}
        Optional<Progress> progress =
                jdbc.sql("SELECT log_id, last_sequence FROM projection").query(Progress.class).optional();
        if (progress.isPresent() && progress.get().logId() == id
                && progress.get().lastSequence() <= core.durable().sequence()) {
            return progress.get().lastSequence();
        }
        log.info("Rebuilding history from the start of the command log");
        transaction.executeWithoutResult(status -> {
            jdbc.sql("TRUNCATE projection, guest_order, trade, candle").update();
            jdbc.sql("INSERT INTO projection (log_id, last_sequence) VALUES (?, 0)").param(id).update();
        });
        return 0;
    }

    private void save(Changes changes, long from, long to) {
        int updated = jdbc.sql("UPDATE projection SET last_sequence = ? WHERE last_sequence = ?")
                .params(to, from).update();
        if (updated != 1) {
            throw new IllegalStateException("History was changed by something else since sequence " + from);
        }
        run("""
                INSERT INTO guest_order
                    (order_id, account_id, instrument, side, type, price, quantity, status, created_at)
                VALUES (:order, :account, :instrument, :side, :type, :price, :quantity, 'OPEN', :time)
                """, changes.orders);
        run("""
                INSERT INTO trade (sequence, trade_index, instrument, price, quantity, taker_side, traded_at)
                VALUES (:sequence, :index, :instrument, :price, :quantity, :side, :time)
                """, changes.trades);
        run("""
                UPDATE guest_order SET
                    filled = filled + :quantity,
                    filled_value = filled_value + :value,
                    status = CASE WHEN filled + :quantity = quantity THEN 'FILLED' ELSE status END
                WHERE order_id = :order
                """, changes.fills);
        run("""
                UPDATE guest_order SET status = 'CANCELLED', reason = :reason WHERE order_id = :order
                """, changes.cancels);
        run("""
                INSERT INTO candle (instrument, starts_at, open, high, low, close, volume)
                VALUES (:instrument, :start, :price, :price, :price, :price, :quantity)
                ON CONFLICT (instrument, starts_at) DO UPDATE SET
                    high = greatest(candle.high, excluded.high),
                    low = least(candle.low, excluded.low),
                    close = excluded.close,
                    volume = candle.volume + excluded.volume
                """, changes.trades);
    }

    private void run(String sql, List<MapSqlParameterSource> rows) {
        if (!rows.isEmpty()) {
            batch.batchUpdate(sql, rows.toArray(MapSqlParameterSource[]::new));
        }
    }

    /** Database rows for a run of commands. Bots place far too many orders to be worth keeping. */
    private static final class Changes {
        final List<MapSqlParameterSource> orders = new ArrayList<>();
        final List<MapSqlParameterSource> trades = new ArrayList<>();
        final List<MapSqlParameterSource> fills = new ArrayList<>();
        final List<MapSqlParameterSource> cancels = new ArrayList<>();

        void add(long sequence, long time, Event event, Engine engine) {
            switch (event) {
                case Event.OrderAccepted e when isGuest(engine, e.account()) -> orders.add(row(Map.of(
                        "order", e.order(), "account", e.account(), "instrument", e.instrument(),
                        "side", e.side().name(), "type", e.type().name(), "price", e.price(),
                        "quantity", e.quantity(), "time", time)));
                case Event.OrderCancelled e when isGuest(engine, e.account()) ->
                        cancels.add(row(Map.of("order", e.order(), "reason", e.reason().name())));
                case Event.Trade e -> {
                    trades.add(row(Map.of(
                            "sequence", sequence, "index", e.index(), "instrument", e.instrument(),
                            "price", e.price(), "quantity", e.quantity(), "side", e.takerSide().name(),
                            "time", time, "start", time - time % CANDLE_MILLIS)));
                    if (isGuest(engine, e.makerAccount())) {
                        fills.add(fill(e.makerOrder(), e));
                    }
                    if (isGuest(engine, e.takerAccount())) {
                        fills.add(fill(e.takerOrder(), e));
                    }
                }
                default -> { }
            }
        }

        private static boolean isGuest(Engine engine, long account) {
            return engine.accountKind(account) == AccountKind.GUEST;
        }

        private static MapSqlParameterSource fill(long order, Event.Trade trade) {
            return row(Map.of("order", order, "quantity", trade.quantity(), "value", trade.price() * trade.quantity()));
        }

        private static MapSqlParameterSource row(Map<String, ?> values) {
            return new MapSqlParameterSource(values);
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            running = false;
        }
    }
}
