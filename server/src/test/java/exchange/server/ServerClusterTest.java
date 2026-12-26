package exchange.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Three real server processes. Guests carry on while leaders die, and nothing they were told is forgotten. */
@Timeout(150)
class ServerClusterTest {
    @TempDir
    Path directory;

    @Test
    void guestsCarryOnWithTheNextLeader() throws Exception {
        String database = Database.create();
        try (var cluster = new ServerCluster(directory, database, 0, "--exchange.crash.cooldown=0s")) {
            int first = cluster.awaitLeader(0);
            Guest guest = Guest.join(cluster.port());
            UUID key = UUID.randomUUID();
            var answer = guest.limit(key, "NIMBLO", "BUY", 10_000, 3);
            assertEquals(200, answer.status());

            // Only the leader answers, and the others say so.
            int follower = first % ServerCluster.SIZE + 1;
            cluster.machines[follower].waitUntilReady();
            var refused = guest.at(cluster.ports[follower]).limit(key, "NIMBLO", "BUY", 10_000, 3);
            assertEquals(503, refused.status());
            assertEquals("NOT_LEADER", refused.body().get("code").asString());

            // The crash button takes the leader. What its last words promised, the next one has.
            awaitAllReachable(guest);
            JsonNode farewell;
            try (var feed = guest.feed()) {
                assertEquals(first, feed.next("snapshot").get("machine").asInt());
                assertEquals(202, guest.send("POST", "/api/crash", null, null).status());
                farewell = feed.next("crashing");
            }
            assertEquals(137, cluster.machines[first].process.waitFor() & 0xFF);
            int second = cluster.awaitLeader(first);
            assertEquals(answer, guest.limit(key, "NIMBLO", "BUY", 10_000, 3), "a retry with the next leader");
            JsonNode moment = guest.get("/api/moments/" + farewell.get("sequence").asLong()).body();
            assertEquals(farewell.get("sequence"), moment.get("sequence"));
            assertEquals(farewell.get("hash"), moment.get("hash"), "the same state at the same command");
            awaitHistory(guest, answer.body().get("orderId").asLong());

            // Two of three are left. Losing another one would stop the exchange, so the button refuses.
            var tooSoon = guest.send("POST", "/api/crash", null, null);
            assertEquals(429, tooSoon.status());

            // The first one comes back, catches up, and then the exchange can lose the second.
            cluster.start(first);
            awaitAllReachable(guest);
            cluster.machines[second].kill();
            cluster.awaitLeader(second);
            assertEquals(answer, guest.limit(key, "NIMBLO", "BUY", 10_000, 3), "a retry with the third leader");
            var cancelled = guest.cancel(UUID.randomUUID(), answer.body().get("orderId").asLong());
            assertEquals(200, cancelled.status());
        }
    }

    private static void awaitAllReachable(Guest guest) throws Exception {
        for (long giveUp = System.nanoTime() + 60_000_000_000L; System.nanoTime() < giveUp; Thread.sleep(50)) {
            var status = guest.get("/api/system");
            if (status.status() == 200) {
                boolean all = true;
                for (JsonNode other : status.body().get("cluster").get("others")) {
                    all &= other.get("reachable").asBoolean() && other.get("behind").asLong() < 100_000;
                }
                if (all) {
                    return;
                }
            }
        }
        throw new AssertionError("The machines did not find each other");
    }

    /** PostgreSQL is filled by the leader, so a new one has to carry on where the last one stopped. */
    private static void awaitHistory(Guest guest, long order) throws Exception {
        for (long giveUp = System.nanoTime() + 30_000_000_000L; System.nanoTime() < giveUp; Thread.sleep(50)) {
            JsonNode system = guest.get("/api/system").body();
            JsonNode orders = guest.get("/api/orders").body();
            if (system.get("projectedSequence").asLong() > order && orders.size() == 1
                    && orders.get(0).get("id").asLong() == order) {
                return;
            }
        }
        throw new AssertionError("The order is missing in the history");
    }

    @Test
    void metricsShowTheCluster() throws Exception {
        try (var server = TestServer.start(directory, Database.create(), "--management.server.port=0")) {
            String metrics = server.context.getEnvironment().getRequiredProperty("local.management.port");
            String measured = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + metrics + "/actuator/prometheus")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            for (String name : new String[] {"exchange_commands_total", "exchange_fsync_seconds_bucket",
                    "exchange_batch_size_count", "exchange_queue_depth", "exchange_projector_lag",
                    "exchange_answer_seconds_bucket", "exchange_cluster_term", "exchange_cluster_reachable",
                    "exchange_cluster_behind", "exchange_leads 1.0"}) {
                assertTrue(measured.contains("\n" + name), "missing " + name);
            }
        }
    }
}
