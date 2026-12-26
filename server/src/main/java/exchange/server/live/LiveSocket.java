package exchange.server.live;

import exchange.server.session.RateLimiter;
import exchange.server.session.Sessions;
import jakarta.servlet.http.Cookie;
import jakarta.websocket.Session;
import java.net.HttpCookie;
import java.util.List;
import java.util.OptionalLong;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** Connects browsers to the publisher. Anyone may watch the market; a session cookie adds the guest's account. */
@Configuration
@EnableWebSocket
class LiveSocket extends TextWebSocketHandler implements WebSocketConfigurer {
    private static final int MAX_VIEWERS = 1_000;
    private static final long SEND_TIMEOUT_MILLIS = 10_000;

    private final Publisher publisher;
    private final Sessions sessions;
    private final RateLimiter resyncs = new RateLimiter(5, 1, System::nanoTime);

    LiveSocket(Publisher publisher, Sessions sessions) {
        this.publisher = publisher;
        this.sessions = sessions;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws"); // only pages from this same origin may connect
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (publisher.viewers() >= MAX_VIEWERS) {
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        session.setTextMessageSizeLimit(256);
        if (session instanceof StandardWebSocketSession standard) {
            standard.getNativeSession(Session.class).getUserProperties()
                    .put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", SEND_TIMEOUT_MILLIS);
        }
        publisher.connect(new Viewer(session, account(session.getHandshakeHeaders()).orElse(-1)));
    }

    /** The only thing a browser can send is a request for a new snapshot. */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if (message.getPayload().equals("resync") && resyncs.allow(session.getId())) {
            publisher.resync(session.getId());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        publisher.disconnect(session.getId());
    }

    private OptionalLong account(HttpHeaders headers) {
        List<Cookie> cookies = headers.getOrEmpty(HttpHeaders.COOKIE).stream()
                .flatMap(header -> java.util.Arrays.stream(header.split(";")))
                .map(String::trim)
                .filter(pair -> pair.contains("="))
                .flatMap(pair -> HttpCookie.parse(pair).stream())
                .map(cookie -> new Cookie(cookie.getName(), cookie.getValue()))
                .toList();
        return sessions.accountId(cookies.toArray(Cookie[]::new));
    }
}
