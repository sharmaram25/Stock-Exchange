package exchange.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.market.Market;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import exchange.engine.View;
import exchange.server.history.Projector;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** The whole server over HTTP and WebSocket, with a real PostgreSQL. Bots are off, so nothing else trades. */
@Timeout(60)
class ServerTest {
    private static final long PRICE = 14_000; // NIMBLO, in cents

    @TempDir
    static Path directory;

    private static TestServer server;

    @BeforeAll
    static void start() {
        server = TestServer.start(directory, Database.create());
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    // ------------------------------------------------------------ sessions

    @Test
    void joiningTwiceFromOneBrowserKeepsTheSameAccount() throws Exception {
        Guest guest = Guest.join(server.port);
        JsonNode first = guest.get("/api/session").body();
        JsonNode second = guest.send("POST", "/api/session", null, null).body();
        assertEquals(first, second);
    }

    @Test
    void tradingNeedsAValidSession() throws Exception {
        Guest stranger = new Guest(server.port);
        assertEquals(401, stranger.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 1).status());

        long account = Guest.join(server.port).get("/api/session").body().get("account").asLong();
        stranger.setCookie(account + ".99999999999999.forged");
        assertEquals(401, stranger.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 1).status());
    }

    @Test
    void oneGuestCannotSeeOrCancelAnothersOrders() throws Exception {
        Guest alice = Guest.join(server.port);
        Guest bob = Guest.join(server.port);
        long order = alice.limit(UUID.randomUUID(), "QUILLO", "BUY", 3_000, 5).body().get("orderId").asLong();
        waitForHistory();

        assertEquals(1, alice.get("/api/orders").body().size());
        assertEquals(0, bob.get("/api/orders").body().size());
        try (var feed = bob.feed()) {
            assertEquals(0, feed.next("account").get("orders").size());
        }

        Guest.Answer attempt = bob.cancel(UUID.randomUUID(), order);
        assertEquals(404, attempt.status());
        assertEquals(attempt, bob.cancel(UUID.randomUUID(), 999_999), "must look the same as a missing order");
        assertEquals(200, alice.cancel(UUID.randomUUID(), order).status());
    }

    // ------------------------------------------------------------ orders

    @Test
    void retryReturnsTheOriginalAnswer() throws Exception {
        Guest guest = Guest.join(server.port);
        UUID key = UUID.randomUUID();
        Guest.Answer first = guest.limit(key, "OSKARA", "BUY", 7_000, 3);

        assertEquals(200, first.status());
        assertEquals(first, guest.limit(key, "OSKARA", "BUY", 7_000, 3));
        Guest.Answer reused = guest.limit(key, "OSKARA", "BUY", 7_000, 4);
        assertEquals("KEY_REUSED", reused.body().get("code").asString());
    }

    @Test
    void refusalsExplainThemselves() throws Exception {
        Guest guest = Guest.join(server.port);
        Map<String, Guest.Answer> answers = new HashMap<>();
        answers.put("INSUFFICIENT_CASH", guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 1_000_000));
        answers.put("INSUFFICIENT_SHARES", guest.limit(UUID.randomUUID(), "NIMBLO", "SELL", PRICE, 101));
        answers.put("INVALID_QUANTITY", guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 0));
        answers.put("PRICE_OUT_OF_RANGE", guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", 1, 1));
        answers.forEach((code, answer) -> {
            assertEquals(422, answer.status());
            assertEquals(code, answer.body().get("code").asString());
            assertFalse(answer.body().get("message").asString().isBlank());
        });

        String fractional = "{\"symbol\":\"NIMBLO\",\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":14000,\"quantity\":1.5}";
        assertEquals(400, guest.send("POST", "/api/orders", UUID.randomUUID(), fractional).status());
        assertEquals(400, guest.send("POST", "/api/orders", null, fractional.replace("1.5", "1")).status());
    }

    @Test
    void floodingIsRateLimited() throws Exception {
        Guest guest = Guest.join(server.port);
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            statuses.add(guest.cancel(UUID.randomUUID(), 1).status());
        }
        assertTrue(statuses.contains(429));
        assertEquals(404, statuses.getFirst());
    }

    // ------------------------------------------------------------ live data

    @Test
    void clientThatMissesAnUpdateNoticesAndRecovers() throws Exception {
        Guest seller = Guest.join(server.port);
        Guest buyer = Guest.join(server.port);
        try (var feed = seller.feed()) {
            BookCopy book = new BookCopy(feed.next("snapshot"));

            seller.limit(UUID.randomUUID(), "TERVIX", "SELL", 21_000, 5);
            feed.next("update"); // lost on the way to the client

            buyer.limit(UUID.randomUUID(), "TERVIX", "BUY", 21_000, 2);
            JsonNode later = feed.next("update");
            assertFalse(book.follows(later), "the gap must be visible in the message itself");

            feed.resync();
            book = new BookCopy(feed.next("snapshot"));
            buyer.limit(UUID.randomUUID(), "TERVIX", "BUY", 20_500, 7);
            JsonNode next = feed.next("update");
            assertTrue(book.follows(next));
            book.apply(next);

            assertEquals(Map.of(20_500L, 7L), book.side("BUY"));
            assertEquals(Map.of(21_000L, 3L), book.side("SELL"));
        }
    }

    @Test
    void fillsReachBothOwnersAndHistory() throws Exception {
        Guest seller = Guest.join(server.port);
        Guest buyer = Guest.join(server.port);
        try (var feed = seller.feed()) {
            feed.next("account");
            seller.limit(UUID.randomUUID(), "BRUMEL", "SELL", 5_500, 10);
            Guest.Answer bought = buyer.market(UUID.randomUUID(), "BRUMEL", "BUY", 4);
            assertEquals(4, bought.body().get("filledQuantity").asLong());
            assertEquals(22_000, bought.body().get("filledValue").asLong());

            JsonNode account;
            do {
                account = feed.next("account");
            } while (account.get("fills").isEmpty());
            assertEquals(4, account.get("fills").get(0).get("quantity").asLong());
            assertEquals(6, account.get("orders").get(0).get("remaining").asLong());
            assertEquals(10_022_000, account.get("cash").asLong());
        }
        waitForHistory();
        JsonNode past = buyer.get("/api/orders").body().get(0);
        assertEquals("FILLED", past.get("status").asString());
        assertEquals(22_000, past.get("filledValue").asLong());
        JsonNode candle = buyer.get("/api/candles/BRUMEL?seconds=15").body().get(0);
        assertEquals(5_500, candle.get("close").asLong());
    }

    // ------------------------------------------------------------ history

    @Test
    void anyRecentMomentCanBeRebuilt() throws Exception {
        Guest guest = Guest.join(server.port);
        Guest other = Guest.join(server.port);
        long order = guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", 10_000, 3).body().get("orderId").asLong();

        JsonNode mine = guest.get("/api/moments/" + order + "?instrument=2").body();
        assertEquals("PLACE", mine.get("command").get("kind").asString());
        assertEquals("you", mine.get("command").get("who").asString());
        assertEquals("NIMBLO", mine.get("book").get("symbol").asString());
        assertEquals(10_000, mine.get("changed").get(0).get("price").asLong());

        // The same moment for someone else, who must not learn whose order it was.
        JsonNode theirs = other.get("/api/moments/" + order).body();
        assertEquals("a guest", theirs.get("command").get("who").asString());
        assertEquals(mine.get("hash"), theirs.get("hash"));

        assertEquals(order - 1, guest.get("/api/moments/" + (order - 1)).body().get("sequence").asLong());
        JsonNode newest = guest.get("/api/moments/999999999").body();
        assertEquals(newest.get("latest"), newest.get("sequence"));
        assertEquals(400, guest.get("/api/moments/5?instrument=9").status());
    }

    @Test
    void historyRebuiltFromTheLogIsIdentical() throws Exception {
        Guest guest = Guest.join(server.port);
        guest.limit(UUID.randomUUID(), "QUILLO", "SELL", 3_900, 9);
        Guest.join(server.port).limit(UUID.randomUUID(), "QUILLO", "BUY", 3_900, 4);
        waitForHistory();
        JdbcClient jdbc = server.bean(JdbcClient.class);
        List<List<Map<String, Object>>> before = tables(jdbc);

        // Looks as if the tables were filled from some other log, so all of it must be thrown away.
        jdbc.sql("UPDATE guest_order SET filled = 1234").update();
        jdbc.sql("DELETE FROM trade").update();
        jdbc.sql("UPDATE projection SET log_id = 1, last_sequence = 0").update();
        guest.limit(UUID.randomUUID(), "QUILLO", "BUY", 1, 1); // refused before the engine: changes nothing
        guest.cancel(UUID.randomUUID(), 0); // logged, which makes the projector notice
        await(() -> jdbc.sql("SELECT log_id FROM projection").query(Long.class).single() != 1);
        waitForHistory();

        assertEquals(before, tables(jdbc));
    }

    private static List<List<Map<String, Object>>> tables(JdbcClient jdbc) {
        return List.of(
                jdbc.sql("SELECT * FROM guest_order ORDER BY order_id").query().listOfRows(),
                jdbc.sql("SELECT * FROM trade ORDER BY sequence, trade_index").query().listOfRows(),
                jdbc.sql("SELECT * FROM candle ORDER BY instrument, starts_at").query().listOfRows());
    }

    // ------------------------------------------------------------ restarts and outages

    @Test
    void sessionsRetriesAndStateSurviveARestart(@TempDir Path other) throws Exception {
        String database = Database.create();
        UUID key = UUID.randomUUID();
        Guest guest;
        Guest.Answer original;
        String hash;
        int port;
        try (TestServer first = TestServer.start(other, database)) {
            port = first.port;
            guest = Guest.join(port);
            original = guest.limit(key, "NIMBLO", "BUY", PRICE, 2);
            Guest.join(port).limit(UUID.randomUUID(), "NIMBLO", "SELL", PRICE, 1);
            hash = first.core().query(StateCodec::hash).join();
        }
        try (TestServer second = TestServer.start(other, database, "--server.port=" + port)) {
            assertEquals(hash, second.core().recovery().hash());
            assertEquals(original, guest.limit(key, "NIMBLO", "BUY", PRICE, 2));
            try (var feed = guest.feed()) {
                assertEquals(PRICE, feed.next("snapshot").get("books").get(0).get("lastPrice").asLong());
            }
        }
    }

    @Test
    void tradingWorksWhileTheDatabaseIsDown(@TempDir Path other) throws Exception {
        try (TestServer alone = TestServer.start(other, "jdbc:postgresql://localhost:1/none")) {
            Guest guest = Guest.join(alone.port);
            assertEquals(200, guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 2).status());
            assertEquals("HISTORY_UNAVAILABLE", guest.get("/api/orders").body().get("code").asString());
        }
    }

    @Test
    void expiredGuestsAreClosedAndTheirOrdersCancelled(@TempDir Path other) throws Exception {
        try (TestServer brief = TestServer.start(other, Database.create(), "--exchange.guest.lifetime=1s")) {
            Guest guest = Guest.join(brief.port);
            guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 2);
            Thread.sleep(1_100);
            assertEquals(401, guest.limit(UUID.randomUUID(), "NIMBLO", "BUY", PRICE, 2).status());

            brief.bean(exchange.server.session.Sessions.class).closeExpired();
            assertEquals(List.of(), brief.core().query(engine -> engine.depth(0, Side.BUY)).join());
            assertEquals(Market.BOTS,
                    brief.core().query(e -> e.accounts().stream().map(View.Account::name).toList()).join());
        }
    }

    // ------------------------------------------------------------ helpers

    private static void waitForHistory() throws InterruptedException {
        long target = server.core().durable().sequence();
        await(() -> server.bean(Projector.class).projectedSequence() >= target);
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            Thread.sleep(10);
        }
    }

    /** What a careful client does with the feed, for TERVIX only. */
    private static final class BookCopy {
        private static final int TERVIX = 3;
        private final Map<String, Map<Long, Long>> sides = Map.of("BUY", new HashMap<>(), "SELL", new HashMap<>());
        private long sequence;

        BookCopy(JsonNode snapshot) {
            sequence = snapshot.get("sequence").asLong();
            JsonNode book = snapshot.get("books").get(TERVIX);
            book.get("bids").forEach(l -> side("BUY").put(l.get("price").asLong(), l.get("quantity").asLong()));
            book.get("asks").forEach(l -> side("SELL").put(l.get("price").asLong(), l.get("quantity").asLong()));
        }

        boolean follows(JsonNode update) {
            return update.get("previous").asLong() == sequence;
        }

        void apply(JsonNode update) {
            sequence = update.get("sequence").asLong();
            for (JsonNode level : update.get("levels")) {
                if (level.get("instrument").asInt() == TERVIX) {
                    var side = side(level.get("side").asString());
                    if (level.get("quantity").asLong() == 0) {
                        side.remove(level.get("price").asLong());
                    } else {
                        side.put(level.get("price").asLong(), level.get("quantity").asLong());
                    }
                }
            }
        }

        Map<Long, Long> side(String side) {
            return sides.get(side);
        }
    }
}
