package exchange.server.live;

import exchange.market.Messages;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.core.ExchangeCore;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.View;
import exchange.market.Market;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A browser that stops reading must not slow down anyone else, and must end up with the right data. */
@Timeout(40)
class SlowViewerTest {
    private static final JsonMapper JSON = new JsonMapper();

    @TempDir
    Path directory;

    private ExchangeCore core;
    private Publisher publisher;
    private long trader;

    private void start(int publisherQueue) throws Exception {
        publisher = new Publisher(JSON, publisherQueue);
        core = ExchangeCore.start(ExchangeCore.Config.defaults(directory), publisher);
        for (Market.Listing listing : Market.LISTINGS) {
            core.submit(new Command.ListInstrument(listing.symbol(), listing.name())).join();
        }
        trader = core.submit(new Command.OpenAccount(
                AccountKind.BOT, "t", 1_000_000_000, List.of(1_000_000L), 10)).join().sequence();
        publisher.start(core);
    }

    @AfterEach
    void stop() throws Exception {
        publisher.stop();
        core.close();
    }

    @Test
    void stuckViewerIsConflatedWhileOthersStayCurrent() throws Exception {
        start(16_384);
        CountDownLatch unblock = new CountDownLatch(1);
        FakeBrowser healthy = new FakeBrowser("healthy", new CountDownLatch(0));
        FakeBrowser stuck = new FakeBrowser("stuck", unblock);
        publisher.connect(new Viewer(healthy.session, -1));
        publisher.connect(new Viewer(stuck.session, -1));

        // More frames than the outbox holds, one command each.
        for (int i = 0; i < 120; i++) {
            order(i);
            healthy.waitFor(core.durable().sequence());
        }
        unblock.countDown();
        long last = core.durable().sequence();
        stuck.waitFor(last);

        assertTrue(stuck.received < 80, "should have been conflated, but got " + stuck.received + " messages");
        assertEquals(2, stuck.snapshots, "one on connecting and one after falling behind");
        assertEquals(engineBids(), stuck.bids());
        assertEquals(engineBids(), healthy.bids());
    }

    @Test
    void overflowingPublisherRecoversWithoutBlockingTheEngine() throws Exception {
        start(4);
        FakeBrowser browser = new FakeBrowser("browser", new CountDownLatch(0));
        publisher.connect(new Viewer(browser.session, -1));
        List<CompletableFuture<?>> answers = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            answers.add(submit(i % 500));
        }
        answers.forEach(CompletableFuture::join);
        browser.waitFor(core.durable().sequence());

        assertTrue(browser.snapshots > 1, "the queue never overflowed");
        assertEquals(engineBids(), browser.bids());
    }

    private void order(int i) {
        submit(i).join();
    }

    private CompletableFuture<?> submit(int i) {
        return core.submit(new Command.PlaceOrder(
                trader, new UUID(1, i), 0, Side.BUY, OrderType.LIMIT, 1 + i, 1));
    }

    private List<Messages.Level> engineBids() {
        return core.query(engine -> engine.depth(0, Side.BUY)).join().stream()
                .map(l -> new Messages.Level(l.price(), l.quantity(), l.orders())).toList();
    }

    /** Applies whatever it is sent, checking the chain of sequence numbers like a real client. */
    private static final class FakeBrowser {
        final WebSocketSession session;
        final BlockingQueue<JsonNode> inbox = new LinkedBlockingQueue<>();
        final java.util.TreeMap<Long, Messages.Level> bids = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        int received;
        int snapshots;
        long sequence;

        FakeBrowser(String id, CountDownLatch gate) {
            session = (WebSocketSession) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {WebSocketSession.class}, (proxy, method, args) ->
                            switch (method.getName()) {
                                case "getId" -> id;
                                case "isOpen" -> true;
                                case "sendMessage" -> {
                                    gate.await();
                                    yield send((TextMessage) args[0]);
                                }
                                default -> null;
                            });
        }

        private Object send(TextMessage message) {
            inbox.add(JSON.readTree(message.getPayload()));
            return null;
        }

        void waitFor(long target) throws InterruptedException {
            while (sequence < target) {
                JsonNode message = inbox.poll(10, TimeUnit.SECONDS);
                assertTrue(message != null, "stopped at " + sequence + " of " + target);
                received++;
                switch (message.get("type").asString()) {
                    case "snapshot" -> {
                        snapshots++;
                        bids.clear();
                        message.get("books").get(0).get("bids").forEach(this::put);
                    }
                    case "update" -> {
                        assertEquals(sequence, message.get("previous").asLong(), "undetected gap");
                        message.get("levels").forEach(this::put);
                    }
                    default -> { }
                }
                sequence = message.get("sequence").asLong();
            }
        }

        private void put(JsonNode level) {
            long price = level.get("price").asLong();
            bids.put(price, new Messages.Level(
                    price, level.get("quantity").asLong(), level.get("orders").asInt()));
        }

        List<Messages.Level> bids() {
            return List.copyOf(bids.values());
        }
    }
}
