package exchange.browser;

import static exchange.browser.LocalCluster.body;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** The browser edition as one machine and as a cluster of three, which must look the same to the page. */
@ParameterizedClass(name = "{0} machines")
@ValueSource(ints = {1, 3})
class LocalExchangeTest {
    @Parameter
    int size;

    private LocalCluster cluster;
    private LocalExchange exchange;
    private List<JsonNode> page;

    @BeforeEach
    void open() throws Exception {
        cluster = new LocalCluster(size);
        exchange = cluster.leader();
        page = cluster.page;
        exchange.connect();
    }

    @Test
    void aFirstVisitStartsWithAMarketAndAChart() throws Exception {
        JsonNode snapshot = page.getLast();
        assertEquals("snapshot", snapshot.get("type").asString());
        assertEquals(5, snapshot.get("books").size());
        snapshot.get("books").forEach(book -> assertTrue(book.get("bids").size() > 5 && book.get("asks").size() > 5));
        assertTrue(body(exchange.candles("NIMBLO", 60)).size() >= 35);
        assertEquals(204, status(exchange.session()));
    }

    @Test
    void tradesLikeTheServer() throws Exception {
        assertEquals(401, status(cluster.place(cluster.key(), "NIMBLO", "BUY", "MARKET", 0, 1)));
        cluster.join();

        JsonNode bought = body(cluster.place(cluster.key(), "NIMBLO", "BUY", "MARKET", 0, 10));
        assertEquals(10, bought.get("filledQuantity").asInt());
        JsonNode account = page.getLast();
        assertEquals(110, account.get("holdings").get(0).get("available").asInt());
        assertEquals(10_000_000 - bought.get("filledValue").asLong(), account.get("cash").asLong());

        String key = cluster.key();
        JsonNode first = cluster.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3);
        assertEquals(first, cluster.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3));
        assertEquals(422, status(cluster.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 4)));
        assertEquals(422, status(cluster.place(cluster.key(), "NIMBLO", "BUY", "LIMIT", 1, 1)));
        long order = body(first).get("orderId").asLong();
        assertEquals(200, status(cluster.cancel(cluster.key(), order)));
        assertEquals(404, status(cluster.cancel(cluster.key(), order)));

        JsonNode past = body(exchange.orders());
        assertEquals(List.of("CANCELLED", "FILLED"), StreamSupport.stream(past.spliterator(), false)
                .map(o -> o.get("status").asString()).toList());
    }

    /** Updates must chain without gaps, or the screen would keep asking for snapshots. */
    @Test
    void messagesFormAChain() throws Exception {
        cluster.join();
        for (int i = 0; i < 200; i++) {
            cluster.trade();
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

    @Test
    void rewindsToAnyCommand() throws Exception {
        cluster.join();
        long order = body(cluster.place(cluster.key(), "NIMBLO", "BUY", "LIMIT", 10_000, 3)).get("orderId").asLong();
        exchange.announceCrash();
        String hash = page.getLast().get("hash").asString();
        cluster.trade();

        JsonNode moment = body(exchange.moment(order, 3));
        assertEquals("PLACE", moment.get("command").get("kind").asString());
        assertEquals("you", moment.get("command").get("who").asString());
        assertEquals("NIMBLO", moment.get("book").get("symbol").asString());
        assertEquals(hash, moment.get("hash").asString());
        assertTrue(moment.get("changed").size() > 0);
        assertTrue(body(exchange.moment(0, 0)).get("command").isNull());
        assertEquals(size == 1 ? "LIST" : "LEAD", body(exchange.moment(1, 0)).get("command").get("kind").asString());
    }

    /** What a visitor can try: sweep the book, see trading pause, and take part in the auction. */
    @Test
    void sweepingTheBookPausesTradingUntilAnAuction() throws Exception {
        cluster.join();
        JsonNode swept = body(cluster.place(cluster.key(), "QUILLO", "BUY", "MARKET", 0, 2_000));
        assertEquals("HALTED", swept.get("reason").asString());
        JsonNode halt = page.stream().filter(m -> m.has("halts") && m.get("halts").size() > 0)
                .toList().getLast().get("halts").get(0);
        assertEquals(cluster.now + 15_000, halt.get("ends").asLong());
        assertEquals("HALTED", cluster.place(cluster.key(), "QUILLO", "BUY", "MARKET", 0, 1)
                .get("body").get("code").asString());

        long order = body(cluster.place(cluster.key(), "QUILLO", "SELL", "LIMIT", 3_000, 5)).get("orderId").asLong();
        halt = page.stream().filter(m -> m.has("halts") && m.get("halts").size() > 0)
                .toList().getLast().get("halts").get(0);
        assertTrue(halt.get("quantity").asLong() >= 5 && halt.get("price").asLong() > 3_500, halt.toString());

        for (long end = cluster.now + 15_000; cluster.now < end; cluster.now += 350) {
            cluster.trade(); // the makers refill the book meanwhile
        }
        cluster.now += 350;
        cluster.trade();
        JsonNode sold = body(exchange.orders()).get(0);
        assertEquals(order, sold.get("id").asLong());
        assertEquals("FILLED", sold.get("status").asString());
        assertTrue(sold.get("filledValue").asLong() > 5 * 3_500);
        assertEquals(1, body(cluster.place(cluster.key(), "QUILLO", "BUY", "MARKET", 0, 1)).get("filledQuantity").asInt());
    }

    @Test
    void anExpiredGuestIsClosed() throws Exception {
        cluster.join();
        cluster.now += 8L * 24 * 60 * 60 * 1_000;
        cluster.trade();
        assertEquals("accountClosed", page.getLast().get("type").asString());
        assertEquals(204, status(exchange.session()));
    }

    private static int status(String reply) {
        return status(LocalCluster.read(reply));
    }

    private static int status(JsonNode reply) {
        return reply.get("status").asInt();
    }
}
