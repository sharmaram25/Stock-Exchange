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
