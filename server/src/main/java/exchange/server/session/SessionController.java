package exchange.server.session;

import exchange.engine.View;
import exchange.server.ExchangeSettings;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/session")
class SessionController {
    /**
     * @param cash   what every guest starts with, to measure results against
     * @param shares the same, of each instrument
     */
    record Session(long account, long expiresAt, long cash, long shares) {}

    private final Sessions sessions;
    private final ExchangeSettings settings;

    SessionController(Sessions sessions, ExchangeSettings settings) {
        this.sessions = sessions;
        this.settings = settings;
    }

    /** 204 when there is none, because for a first visit that is not an error. */
    @GetMapping
    ResponseEntity<Session> current(HttpServletRequest request) {
        return sessions.find(request).map(this::describe).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** Starts a guest session, or returns the one this browser already has. */
    @PostMapping
    ResponseEntity<Session> join(HttpServletRequest request) {
        Optional<View.Account> existing = sessions.find(request);
        if (existing.isPresent()) {
            return ResponseEntity.ok(describe(existing.get()));
        }
        Sessions.Opened opened = sessions.open(request.getRemoteAddr());
        Duration lifetime = settings.guest().lifetime();
        ResponseCookie cookie = ResponseCookie.from(Sessions.COOKIE, opened.token())
                .httpOnly(true).secure(settings.secureCookie()).sameSite("Strict").path("/").maxAge(lifetime).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(describe(opened.account()));
    }

    private Session describe(View.Account account) {
        return new Session(account.id(), sessions.expiresAt(account), settings.guest().cash(), settings.guest().shares());
    }
}
