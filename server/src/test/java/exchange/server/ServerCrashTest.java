package exchange.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Engine;
import exchange.engine.StateCodec;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Kills the real server process while guests and bots are trading, and checks every promise it made. */
@Timeout(120)
class ServerCrashTest {
    private static final int GUESTS = 4;

    record Request(Guest guest, UUID key, String side, long price, long quantity) {
        Guest.Answer send() throws Exception {
            return guest.limit(key, "NIMBLO", side, price, quantity);
        }
    }

    @TempDir
    Path directory;

    @Test
    void answeredOrdersSurviveKillsAtRandomMoments() throws Exception {
        String database = Database.create();
        int port = freePort();
        Random random = new Random();
        ServerProcess server = new ServerProcess(directory, database, port);
        try {
            server.waitUntilReady();
            List<Guest> guests = new ArrayList<>();
            for (int i = 0; i < GUESTS; i++) {
                guests.add(Guest.join(port));
            }
            for (int round = 0; round < 3; round++) {
                Map<Request, Guest.Answer> answered = new ConcurrentHashMap<>();
                List<Thread> traders = guests.stream()
                        .map(guest -> Thread.ofVirtual().start(() -> tradeUntilKilled(guest, answered))).toList();
                Thread.sleep(300 + random.nextInt(1_200));
                server.kill();
                for (Thread trader : traders) {
                    trader.join();
                }
                assertTrue(answered.size() > 5, "too few orders to mean anything: " + answered.size());

                String expected = hashOfCleanReplay();
                assertEquals(expected, hashOfRecovery());

                server = new ServerProcess(directory, database, port);
                server.waitUntilReady();
                assertEquals(expected, guests.getFirst().get("/api/system").body()
                        .get("recovery").get("hash").asString());
                Thread.sleep(2_100); // lets the rate limiter refill
                for (Map.Entry<Request, Guest.Answer> entry : answered.entrySet().stream().limit(15).toList()) {
                    assertEquals(entry.getValue(), entry.getKey().send());
                }
            }
        } finally {
            server.kill();
        }
    }

    @Test
    void crashButtonAnnouncesTheHashThatRecoveryReaches() throws Exception {
        String database = Database.create();
        int port = freePort();
        ServerProcess server = new ServerProcess(directory, database, port);
        try {
            server.waitUntilReady();
            Guest guest = Guest.join(port);
            JsonNode farewell;
            try (var feed = guest.feed()) {
                feed.next("snapshot");
                assertEquals(401, new Guest(port).send("POST", "/api/crash", null, null).status());
                assertEquals(202, guest.send("POST", "/api/crash", null, null).status());
                farewell = feed.next("crashing");
            }
            assertEquals(137, server.process.waitFor() & 0xFF);

            server = new ServerProcess(directory, database, port);
            server.waitUntilReady();
            JsonNode status = guest.get("/api/system").body();
            assertEquals(farewell.get("hash"), status.get("recovery").get("hash"));
            assertEquals(farewell.get("sequence"), status.get("recovery").get("lastSequence"));
            assertEquals(429, guest.send("POST", "/api/crash", null, null).status(), "cooldown must survive");
        } finally {
            server.kill();
        }
    }

    private static void tradeUntilKilled(Guest guest, Map<Request, Guest.Answer> answered) {
        Random random = new Random();
        try {
            while (true) {
                Request request = new Request(
                        guest, UUID.randomUUID(), random.nextBoolean() ? "BUY" : "SELL",
                        14_150 + random.nextInt(200), 1 + random.nextInt(3));
                Guest.Answer answer = request.send();
                if (answer.status() == 200 || answer.status() == 422) {
                    answered.put(request, answer);
                } else {
                    Thread.sleep(50);
                }
            }
        } catch (Exception killed) {
            // The connection broke, so the last request has no answer and nothing is promised about it.
        }
    }

    private String hashOfCleanReplay() throws IOException {
        Engine engine = new Engine();
        try (LogReader reader = LogReader.open(directory.resolve("commands.log"))) {
            while (reader.next()) {
                engine.apply(reader.sequence(), reader.timestamp(), reader.command(), event -> {});
            }
        }
        return StateCodec.hash(engine);
    }

    private String hashOfRecovery() throws IOException {
        try (DataDirectory data = DataDirectory.open(directory)) {
            DataDirectory.Recovered recovered = data.recover();
            recovered.log().close();
            return recovered.report().hash();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
