package exchange.server.bench;

import exchange.engine.Command;
import exchange.server.Database;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole server in its own process, over HTTP on the same machine: sessions, JSON, queue, fsync,
 * matching, live feed and the PostgreSQL projection. Guest limits are raised; everything else is as shipped.
 */
final class HttpLoad {
    private static final int GUESTS = 100;
    private static final JsonMapper JSON = new JsonMapper();

    public static void main(String[] args) throws Exception {
        int port = 8099;
        String base = "http://localhost:" + port;
        Path directory = Files.createTempDirectory("exchange-http-load");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx1g",
                "-cp", System.getProperty("java.class.path"), "exchange.server.ExchangeApplication",
                "--server.port=" + port, "--exchange.data-directory=" + directory,
                "--spring.datasource.url=" + Database.create(), "--spring.datasource.username=postgres",
                "--exchange.guest.joins-per-minute=100000", "--exchange.guest.orders-per-second=1000000",
                "--exchange.guest.max-commands=1000000", "--exchange.guest.cash=1000000000000",
                "--exchange.guest.shares=100000000"));
        Process server = new ProcessBuilder(command)
                .redirectErrorStream(true).redirectOutput(directory.resolve("server-output.txt").toFile()).start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::destroyForcibly));

        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            while (true) {
                try {
                    http.send(HttpRequest.newBuilder(URI.create(base + "/api/system")).build(),
                            HttpResponse.BodyHandlers.discarding());
                    break;
                } catch (java.io.IOException notYet) {
                    Thread.sleep(100);
                }
            }
            Map<Long, String> cookies = new HashMap<>();
            for (int i = 0; i < GUESTS; i++) {
                var joined = http.send(HttpRequest.newBuilder(URI.create(base + "/api/session"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                cookies.put(JSON.readTree(joined.body()).get("account").asLong(),
                        joined.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0]);
            }
            Workload workload = new Workload(List.copyOf(cookies.keySet()));
            run(http, base, cookies, workload, 1_000, 5); // warm-up, not reported
            run(http, base, cookies, workload, 4_000, 6);
            System.out.println(OpenLoop.Outcome.HEADER);
            for (int rate : OpenLoop.rates(args, 500, 1_000, 2_000, 4_000, 8_000, 12_000)) {
                System.out.println(run(http, base, cookies, workload, rate, 7));
            }
        }
        System.exit(0);
    }

    private static OpenLoop.Outcome run(
            HttpClient http, String base, Map<Long, String> cookies, Workload workload, int rate, int seconds) {
        return OpenLoop.run(rate, seconds, i -> {
            Command.Trader command = workload.next();
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .header("Cookie", cookies.get(command.account()))
                    .header("Idempotency-Key", command.key().toString());
            switch (command) {
                case Command.CancelOrder cancel ->
                        request.uri(URI.create(base + "/api/orders/" + cancel.order())).DELETE();
                case Command.PlaceOrder order -> request.uri(URI.create(base + "/api/orders"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"symbol":"NIMBLO","side":"%s","type":"%s","price":%d,"quantity":%d}
                                """.formatted(order.side(), order.type(), order.price(), order.quantity())));
            }
            CompletableFuture<HttpResponse<String>> answer =
                    http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
            return answer.thenApply(response -> {
                if (response.statusCode() == 200 && command instanceof Command.PlaceOrder) {
                    var body = JSON.readTree(response.body());
                    if (body.get("restingQuantity").asLong() > 0) {
                        workload.placed(command.account(), body.get("orderId").asLong());
                    }
                }
                // Cancelling an order that has just been filled is a normal answer, not a failure.
                return response.statusCode() == 200 || response.statusCode() == 404;
            });
        });
    }
}
