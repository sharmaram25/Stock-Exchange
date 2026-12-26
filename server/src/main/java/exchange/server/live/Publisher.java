package exchange.server.live;

import exchange.core.ClusterStatus;
import exchange.core.EventSink;
import exchange.core.ExchangeCore;
import exchange.engine.Event;
import exchange.market.MarketView;
import exchange.market.Messages;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns engine events into WebSocket messages on a thread of its own. The engine's thread only drops
 * events into a bounded queue; if that overflows, this thread starts again from a fresh copy of the
 * engine's state rather than making the engine wait.
 */
@Component
public class Publisher implements EventSink {
    private static final Logger log = LoggerFactory.getLogger(Publisher.class);
    private static final long FRAME_MILLIS = 40;
    private static final long HEARTBEAT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private record Batch(long sequence, long time, List<Event> events) {}

    private final JsonMapper json;
    private final String processId = UUID.randomUUID().toString().substring(0, 8);
    private final ArrayBlockingQueue<Batch> events;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final Map<String, Viewer> viewers = new ConcurrentHashMap<>();

    private volatile boolean overflowed;
    private volatile boolean running = true;
    private volatile long[] lastPrices = new long[0];
    private ExchangeCore core;
    private Thread thread;

    // Used by the publisher thread only.
    private MarketView view;
    private long sentSequence;
    private long lastSend = System.nanoTime();

    @org.springframework.beans.factory.annotation.Autowired
    public Publisher(JsonMapper json) {
        this(json, 16_384);
    }

    Publisher(JsonMapper json, int queueCapacity) {
        this.json = json;
        this.events = new ArrayBlockingQueue<>(queueCapacity);
    }

    public void start(ExchangeCore exchange) {
        core = exchange;
        reload();
        thread = Thread.ofPlatform().name("exchange-publisher").daemon().start(this::run);
    }

    @jakarta.annotation.PreDestroy
    public void stop() {
        running = false;
    }

    /** Called on the engine's thread. */
    @Override
    public void accept(long sequence, long timestamp, List<Event> changes) {
        if (!events.offer(new Batch(sequence, timestamp, changes))) {
            overflowed = true;
        }
    }

    public String processId() {
        return processId;
    }

    public int viewers() {
        return viewers.size();
    }

    /** The last traded price in ticks, up to one frame old. */
    public long lastPrice(int instrument) {
        return lastPrices[instrument];
    }

    void connect(Viewer viewer) {
        viewers.put(viewer.session.getId(), viewer);
    }

    void disconnect(String sessionId) {
        Viewer viewer = viewers.remove(sessionId);
        if (viewer != null) {
            viewer.close();
        }
    }

    void resync(String sessionId) {
        Viewer viewer = viewers.get(sessionId);
        if (viewer != null) {
            tasks.add(() -> viewer.needsSnapshot = true);
        }
    }

    /** Tells everyone the exchange is about to be killed, after everything that happened before it. */
    public void announceCrash(long sequence, String hash) {
        tasks.add(() -> {
            publishFrame();
            TextMessage message = encode(new Messages.Crashing("crashing", sequence, hash));
            viewers.values().forEach(viewer -> viewer.send(message));
        });
    }

    private void run() {
        boolean led = core.leads();
        while (running) {
            try {
                if (led && !core.leads()) {
                    viewers.values().forEach(Viewer::leave); // they will find the new leader
                }
                led = core.leads();
                publishFrame();
                for (Runnable task; (task = tasks.poll()) != null; ) {
                    task.run();
                }
                Thread.sleep(FRAME_MILLIS);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                log.error("Publishing failed, starting again from the engine's state", e);
                overflowed = true;
            }
        }
    }

    /** Sends everything that changed since the last frame. Encoded once, however many are watching. */
    private void publishFrame() {
        if (overflowed) {
            reload();
            viewers.values().forEach(viewer -> viewer.needsSnapshot = true);
        }
        for (Batch batch; (batch = events.poll()) != null; ) {
            if (batch.sequence() > view.sequence() + 1) {
                overflowed = true; // something was dropped, so this frame ends where the view is still right
                break;
            }
            if (batch.sequence() == view.sequence() + 1) {
                view.apply(batch.sequence(), batch.time(), batch.events());
            }
        }

        boolean changed = view.sequence() > sentSequence;
        boolean quiet = System.nanoTime() - lastSend > HEARTBEAT_NANOS;
        Messages.Update update = view.takeUpdate(sentSequence);
        sentSequence = view.sequence();
        rememberPrices();
        if (changed || quiet) {
            TextMessage message =
                    encode(changed ? update : new Messages.Heartbeat("heartbeat", sentSequence));
            viewers.values().stream().filter(viewer -> !viewer.needsSnapshot).forEach(viewer -> viewer.send(message));
            lastSend = System.nanoTime();
        }
        sendAccounts();
        sendSnapshots();
    }

    private void sendAccounts() {
        for (long id : view.takeChangedAccounts()) {
            List<Viewer> owners = viewers.values().stream()
                    .filter(viewer -> viewer.account == id && !viewer.needsSnapshot).toList();
            if (owners.isEmpty()) {
                view.forgetFills(id);
            } else {
                Messages.Account account = view.takeAccount(id);
                TextMessage message = encode(account != null ? account : new Messages.AccountClosed("accountClosed"));
                owners.forEach(viewer -> viewer.send(message));
            }
        }
    }

    private void sendSnapshots() {
        TextMessage market = null;
        for (Viewer viewer : viewers.values()) {
            if (!viewer.needsSnapshot || !viewer.hasCaughtUp()) {
                continue;
            }
            if (market == null) {
                ClusterStatus cluster = core.cluster();
                market = encode(new Messages.Snapshot("snapshot", sentSequence, processId,
                        cluster == null ? 0 : cluster.self(), cluster == null ? 0 : cluster.term(), core.recovery(),
                        view.books(), view.recentTrades()));
            }
            viewer.needsSnapshot = false;
            viewer.send(market);
            if (viewer.account >= 0) {
                Messages.Account account = view.takeAccount(viewer.account);
                viewer.send(encode(account != null ? account : new Messages.AccountClosed("accountClosed")));
            }
        }
    }

    private void reload() {
        overflowed = false; // before copying, so an overflow during the copy is noticed next time
        view = new MarketView(core.query(MarketView.Seed::of).join(), view);
        rememberPrices();
    }

    private void rememberPrices() {
        long[] prices = new long[exchange.market.Market.LISTINGS.size()];
        for (int i = 0; i < prices.length; i++) {
            prices[i] = view.lastPrice(i);
        }
        lastPrices = prices;
    }

    private TextMessage encode(Object message) {
        return new TextMessage(json.writeValueAsString(message));
    }
}
