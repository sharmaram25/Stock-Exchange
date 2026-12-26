package exchange.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Two real server processes. The first dies for good and a guest carries on with the second. */
@Timeout(120)
class ServerFailoverTest {
    @TempDir
    Path machines;

    @Test
    void aGuestCarriesOnWithThePromotedStandby() throws Exception {
        String database = Database.create();
        int port = freePort();
        int replica = freePort();
        int metrics = freePort();
        int second = freePort();
        Path first = Files.createDirectory(machines.resolve("first"));
        Path copy = Files.createDirectory(machines.resolve("copy"));
        // The key that signs sessions is configuration, not data, so both machines are given the same one.
        String key = "--exchange.session-key=test-key-shared-by-both-machines-1234";
        ServerProcess primary = new ServerProcess(first, database, port, output(first), key,
                "--exchange.replica.port=" + replica, "--exchange.replica.required=true",
                "--management.server.port=" + metrics);
        ServerProcess standby = new ServerProcess(copy, database, second, output(copy), key,
                "--exchange.standby-of=localhost:" + replica);
        try {
            primary.waitUntilReady(); // which it only is once the standby confirmed the first commands
            Guest guest = Guest.join(port);
            UUID order = UUID.randomUUID();
            var answer = guest.limit(order, "NIMBLO", "BUY", 10_000, 3);
            assertEquals(200, answer.status());
            assertEquals("IN_SYNC", guest.get("/api/system").body().get("standby").asString());

            String measured = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + metrics + "/actuator/prometheus")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            for (String name : new String[] {"exchange_commands_total", "exchange_fsync_seconds_bucket",
                    "exchange_batch_size_count", "exchange_queue_depth", "exchange_projector_lag",
                    "exchange_standby_confirm_seconds_bucket"}) {
                assertTrue(measured.contains("\n" + name), "missing " + name);
            }
            assertTrue(measured.contains("\nexchange_standby_in_sync 1.0"), "should be in sync");

            primary.kill();
            Files.createFile(copy.resolve("promote"));
            standby.waitUntilReady();
            assertEquals(answer, guest.at(second).limit(order, "NIMBLO", "BUY", 10_000, 3), "a retry on the new machine");

            standby.kill();
            standby = new ServerProcess(copy, database, second, output(copy), key,
                    "--exchange.standby-of=localhost:" + replica);
            standby.waitUntilReady(); // it remembers that it was promoted
        } finally {
            primary.kill();
            standby.kill();
        }
    }

    private static ProcessBuilder.Redirect output(Path directory) {
        return ProcessBuilder.Redirect.appendTo(directory.resolve("server-output.txt").toFile());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
