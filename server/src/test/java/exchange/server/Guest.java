package exchange.server;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A browser's view of the API: keeps cookies, speaks JSON. */
final class Guest {
    static final JsonMapper JSON = new JsonMapper();

    record Answer(int status, JsonNode body) {}

    private final CookieManager cookies = new CookieManager();
    private final HttpClient http =
            HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build();
    private final String host;

    Guest(int port) {
        host = "localhost:" + port;
    }

    static Guest join(int port) throws Exception {
        Guest guest = new Guest(port);
        Answer answer = guest.send("POST", "/api/session", null, null);
        if (answer.status() != 200) {
            throw new AssertionError(answer);
        }
        return guest;
    }

    Answer limit(UUID key, String symbol, String side, long price, long quantity) throws Exception {
        return send("POST", "/api/orders", key, """
                {"symbol":"%s","side":"%s","type":"LIMIT","price":%d,"quantity":%d}
                """.formatted(symbol, side, price, quantity));
    }

    Answer market(UUID key, String symbol, String side, long quantity) throws Exception {
        return send("POST", "/api/orders", key, """
                {"symbol":"%s","side":"%s","type":"MARKET","quantity":%d}
                """.formatted(symbol, side, quantity));
    }

    Answer cancel(UUID key, long order) throws Exception {
        return send("DELETE", "/api/orders/" + order, key, null);
    }

    Answer get(String path) throws Exception {
        return send("GET", path, null, null);
    }

    Answer send(String method, String path, UUID key, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + host + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (key != null) {
            request.header("Idempotency-Key", key.toString());
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Answer(
                response.statusCode(), response.body().isEmpty() ? null : JSON.readTree(response.body()));
    }

    /** The session cookie's value, which FIX clients use as their password. */
    String token() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("session")).findFirst().orElseThrow().getValue();
    }

    /** The same guest, talking to another server. */
    Guest at(int port) {
        Guest guest = new Guest(port);
        guest.setCookie(token());
        return guest;
    }

    void setCookie(String value) {
        cookies.getCookieStore().removeAll();
        var cookie = new java.net.HttpCookie("session", value);
        cookie.setPath("/");
        cookie.setVersion(0);
        cookies.getCookieStore().add(URI.create("http://" + host), cookie);
    }

    Feed feed() {
        return new Feed();
    }

    /** A WebSocket connection carrying this guest's cookie. */
    final class Feed implements WebSocket.Listener, AutoCloseable {
        private final BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();
        private final WebSocket socket;

        private Feed() {
            socket = http.newWebSocketBuilder().buildAsync(URI.create("ws://" + host + "/ws"), this).join();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(JSON.readTree(partial.toString()));
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        void resync() {
            socket.sendText("resync", true).join();
        }

        JsonNode next() throws InterruptedException {
            JsonNode message = messages.poll(10, TimeUnit.SECONDS);
            if (message == null) {
                throw new AssertionError("No message arrived within 10 seconds");
            }
            return message;
        }

        /** Skips messages until one of this type arrives. */
        JsonNode next(String type) throws InterruptedException {
            while (true) {
                JsonNode message = next();
                if (message.get("type").asString().equals(type)) {
                    return message;
                }
            }
        }

        @Override
        public void close() {
            socket.abort();
        }
    }
}
