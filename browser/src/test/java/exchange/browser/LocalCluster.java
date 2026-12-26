package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import exchange.raft.Message;
import exchange.raft.Raft;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What the web page does, on one thread: runs the machines, carries their messages and asks whoever leads. */
final class LocalCluster {
    static final JsonMapper JSON = JsonMapper.shared();
    private static final int ELECTION = 800;

    private record Sent(int from, int to, byte[] message) {}

    final Random random = new Random(11);
    /** What every page message was, whichever machine sent it. */
    final List<JsonNode> page = new ArrayList<>();
    final Map<Integer, LocalExchange> machines = new HashMap<>();
    final MemoryStorage[] logs;
    private final MemoryStorage[] votes;
    private final int size;
    private final Deque<Sent> wire = new ArrayDeque<>();
    private final Map<Integer, JsonNode> replies = new HashMap<>();
    private final Map<Integer, JsonNode> statuses = new HashMap<>();
    private int requests;
    private long uptime;
    long now = 1_800_000_000_000L;

    LocalCluster(int size) throws IOException {
        this.size = size;
        logs = new MemoryStorage[size + 1];
        votes = new MemoryStorage[size + 1];
        for (int id = 1; id <= size; id++) {
            logs[id] = new MemoryStorage();
            votes[id] = new MemoryStorage();
        }
        for (int id = 1; id <= size; id++) {
            start(id);
        }
        awaitLeader();
    }

    void start(int id) throws IOException {
        List<Integer> others = new ArrayList<>();
        for (int other = 1; other <= size; other++) {
            if (other != id) {
                others.add(other);
            }
        }
        Raft.Settings settings = size == 1 ? Raft.Settings.ALONE
                : new Raft.Settings(id, others, ELECTION, ELECTION / 8, 1 << 18);
        machines.put(id, new LocalExchange(settings, logs[id], new VoteLog(votes[id]),
                (to, message) -> wire.add(new Sent(id, to, Message.encode(message))), "process-" + id + "-" + uptime,
                () -> now, () -> uptime, new LocalExchange.Page() {
                    @Override
                    public void message(String json) {
                        page.add(JSON.readTree(json));
                    }

                    @Override
                    public void reply(int request, String json) {
                        replies.put(request, JSON.readTree(json));
                    }

                    @Override
                    public void status(String json) {
                        statuses.put(id, JSON.readTree(json));
                    }
                }, random));
    }

    /** What was not flushed is gone. */
    void kill(int id) {
        machines.remove(id);
        statuses.remove(id);
        logs[id] = new MemoryStorage(logs[id], logs[id].safe);
        votes[id] = new MemoryStorage(votes[id], votes[id].safe);
    }

    void pass(int millis) throws IOException {
        for (int i = 0; i < millis; i += 25) {
            uptime += 25;
            now += 25;
            for (LocalExchange machine : List.copyOf(machines.values())) {
                machine.wake();
            }
            carry();
        }
    }

    private void carry() throws IOException {
        while (!wire.isEmpty()) {
            Sent sent = wire.removeFirst();
            LocalExchange machine = machines.get(sent.to());
            if (machine != null && machines.containsKey(sent.from())) {
                machine.receive(sent.message());
                while (machine.isBehind()) {
                    machine.wake();
                }
            }
        }
    }

    /** One round of the bots. */
    void trade() throws IOException {
        for (LocalExchange machine : List.copyOf(machines.values())) {
            machine.trade();
        }
        carry();
    }

    int awaitLeader() throws IOException {
        for (int i = 0; i < 1_000; i++) {
            for (JsonNode status : statuses.values()) {
                if (status.get("leads").asBoolean()) {
                    return size == 1 ? 1 : status.get("self").asInt();
                }
            }
            pass(25);
        }
        throw new AssertionError("no leader: " + statuses);
    }

    LocalExchange leader() throws IOException {
        return machines.get(awaitLeader());
    }

    JsonNode status(int id) {
        return statuses.get(id);
    }

    // ---------------------------------------------------------------- requests

    interface Request {
        void send(int id) throws IOException;
    }

    /** The answer, or null if the machine died before giving one. */
    JsonNode ask(Request request) {
        int id = ++requests;
        try {
            request.send(id);
            carry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return replies.remove(id);
    }

    JsonNode place(String key, String symbol, String side, String type, long price, long quantity) throws IOException {
        LocalExchange leader = leader();
        return ask(id -> leader.place(id, key, symbol, side, type, price, quantity));
    }

    JsonNode cancel(String key, long order) throws IOException {
        LocalExchange leader = leader();
        return ask(id -> leader.cancel(id, key, order));
    }

    void join() throws IOException {
        LocalExchange leader = leader();
        body(ask(leader::join));
    }

    String key() {
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }

    static JsonNode read(String json) {
        return JSON.readTree(json);
    }

    static JsonNode body(JsonNode reply) {
        assertEquals(200, reply.get("status").asInt(), reply.toString());
        return reply.get("body");
    }

    static JsonNode body(String reply) {
        return body(read(reply));
    }
}
