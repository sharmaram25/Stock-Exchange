package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LocalExchangeTest {
    private static final JsonMapper JSON = JsonMapper.shared();

    private final MemoryStorage storage = new MemoryStorage();
    private final List<JsonNode> page = new ArrayList<>();
    private final Random random = new Random(11);
    private long now = 1_800_000_000_000L;

    @Test
    void aFirstVisitStartsWithAMarketAndAChart() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        JsonNode snapshot = page.getLast();
        assertEquals("snapshot", snapshot.get("type").asString());
        assertEquals(5, snapshot.get("books").size());
        snapshot.get("books").forEach(book -> assertTrue(book.get("bids").size() > 5 && book.get("asks").size() > 5));
        assertTrue(body(exchange.candles("NIMBLO", 60)).size() >= 35);
        assertEquals(204, status(exchange.session()));
    }

    @Test
    void tradesLikeTheServer() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        assertEquals(401, status(exchange.place(key(), "NIMBLO", "BUY", "MARKET", 0, 1)));
        exchange.join();

        JsonNode bought = body(exchange.place(key(), "NIMBLO", "BUY", "MARKET", 0, 10));
        assertEquals(10, bought.get("filledQuantity").asInt());
        JsonNode account = page.getLast();
        assertEquals(110, account.get("holdings").get(0).get("available").asInt());
        assertEquals(10_000_000 - bought.get("filledValue").asLong(), account.get("cash").asLong());

        String key = key();
        String first = exchange.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3);
        assertEquals(first, exchange.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3));
        assertEquals(422, status(exchange.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 4)));
        assertEquals(422, status(exchange.place(key(), "NIMBLO", "BUY", "LIMIT", 1, 1)));
        long order = body(first).get("orderId").asLong();
        assertEquals(200, status(exchange.cancel(key(), order)));
        assertEquals(404, status(exchange.cancel(key(), order)));

        JsonNode past = body(exchange.orders());
        assertEquals(List.of("CANCELLED", "FILLED"), StreamSupport.stream(past.spliterator(), false)
                .map(o -> o.get("status").asString()).toList());
    }

    /** Updates must chain without gaps, or the screen would keep asking for snapshots. */
    @Test
    void messagesFormAChain() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        exchange.join();
        for (int i = 0; i < 200; i++) {
            exchange.tick();
        }
        long sequence = -1;
        for (JsonNode message : page) {
            switch (message.get("type").asString()) {
                case "snapshot", "heartbeat" -> sequence = message.get("sequence").asLong();
                case "update" -> {
                    assertEquals(sequence, message.get("previous").asLong());
                    sequence = message.get("sequence").asLong();
                }
                default -> { }
            }
        }
        assertEquals(sequence, body(exchange.system()).get("sequence").asLong());
    }

    /** Killed at any byte of the last, unflushed write: everything flushed before it comes back. */
    @Test
    void survivesBeingKilledAtAnyByte() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        exchange.join();
        for (int round = 0; round < 25; round++) {
            exchange.tick();
            exchange.announceCrash();
            JsonNode before = page.getLast();
            int durable = storage.flushed;
            exchange.place(key(), "QUILLO", "BUY", "LIMIT", 3_000, 1);
            int after = storage.flushed;

            int survived = durable + random.nextInt(after - durable);
            LocalExchange recovered = open(new MemoryStorage(storage, survived));
            JsonNode recovery = body(recovered.system()).get("recovery");
            assertEquals(before.get("hash"), recovery.get("hash"));
            assertEquals(before.get("sequence"), recovery.get("lastSequence"));
            assertEquals(survived - durable, recovery.get("truncatedBytes").asInt());
            assertEquals(200, status(recovered.session()));
        }
    }

    @Test
    void rewindsToAnyCommand() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        exchange.join();
        long order = body(exchange.place(key(), "NIMBLO", "BUY", "LIMIT", 10_000, 3)).get("orderId").asLong();
        exchange.announceCrash();
        String hash = page.getLast().get("hash").asString();
        exchange.tick();

        JsonNode moment = body(exchange.moment(order, 3));
        assertEquals("PLACE", moment.get("command").get("kind").asString());
        assertEquals("you", moment.get("command").get("who").asString());
        assertEquals("NIMBLO", moment.get("book").get("symbol").asString());
        assertEquals(hash, moment.get("hash").asString());
        assertTrue(moment.get("changed").size() > 0);
        assertTrue(body(exchange.moment(0, 0)).get("command").isNull());
        assertEquals("LIST", body(exchange.moment(1, 0)).get("command").get("kind").asString());
    }

    /** What a visitor can try: sweep the book, see trading pause, and take part in the auction. */
    @Test
    void sweepingTheBookPausesTradingUntilAnAuction() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        exchange.join();
        JsonNode swept = body(exchange.place(key(), "QUILLO", "BUY", "MARKET", 0, 2_000));
        assertEquals("HALTED", swept.get("reason").asString());
        JsonNode halt = page.stream().filter(m -> m.has("halts") && m.get("halts").size() > 0)
                .toList().getLast().get("halts").get(0);
        assertEquals(now + 15_000, halt.get("ends").asLong());
        assertEquals("HALTED", JSON.readTree(exchange.place(key(), "QUILLO", "BUY", "MARKET", 0, 1))
                .get("body").get("code").asString());

        long order = body(exchange.place(key(), "QUILLO", "SELL", "LIMIT", 3_000, 5)).get("orderId").asLong();
        halt = page.stream().filter(m -> m.has("halts") && m.get("halts").size() > 0)
                .toList().getLast().get("halts").get(0);
        assertTrue(halt.get("quantity").asLong() >= 5 && halt.get("price").asLong() > 3_500, halt.toString());

        for (long end = now + 15_000; now < end; now += 350) {
            exchange.tick(); // the makers refill the book meanwhile
        }
        now += 350;
        exchange.tick();
        JsonNode sold = body(exchange.orders()).get(0);
        assertEquals(order, sold.get("id").asLong());
        assertEquals("FILLED", sold.get("status").asString());
        assertTrue(sold.get("filledValue").asLong() > 5 * 3_500);
        assertEquals(1, body(exchange.place(key(), "QUILLO", "BUY", "MARKET", 0, 1)).get("filledQuantity").asInt());
    }

    @Test
    void anExpiredGuestIsClosed() throws Exception {
        LocalExchange exchange = open(storage);
        exchange.connect();
        exchange.join();
        now += 8L * 24 * 60 * 60 * 1_000;
        exchange.tick();
        assertEquals("accountClosed", page.getLast().get("type").asString());
        assertEquals(204, status(exchange.session()));
    }

    private LocalExchange open(MemoryStorage log) throws Exception {
        return new LocalExchange(log, "test", () -> now, text -> page.add(JSON.readTree(text)), random);
    }

    private String key() {
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }

    private static int status(String reply) {
        return JSON.readTree(reply).get("status").asInt();
    }

    private static JsonNode body(String reply) {
        JsonNode read = JSON.readTree(reply);
        assertEquals(200, read.get("status").asInt(), reply);
        return read.get("body");
    }
}
