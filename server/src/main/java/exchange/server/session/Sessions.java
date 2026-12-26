package exchange.server.session;

import exchange.core.ExchangeCore;
import exchange.core.ExchangeUnavailableException;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Result;
import exchange.engine.View;
import exchange.server.ApiException;
import exchange.server.ExchangeSettings;
import exchange.market.Market;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Opens, recognises and expires guest accounts. */
@Service
public class Sessions {
    static final String COOKIE = "session";
    private static final Logger log = LoggerFactory.getLogger(Sessions.class);

    record Opened(View.Account account, String token) {}

    private final ExchangeCore core;
    private final SessionToken tokens;
    private final ExchangeSettings.Guest settings;
    private final RateLimiter joins;

    Sessions(ExchangeCore core, SessionToken tokens, ExchangeSettings settings) {
        this.core = core;
        this.tokens = tokens;
        this.settings = settings.guest();
        this.joins = new RateLimiter(
                this.settings.joinsPerMinute(), this.settings.joinsPerMinute() / 60.0, System::nanoTime);
    }

    Opened open(String address) {
        if (!joins.allow(address)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Too many new sessions from your network. Please wait a minute.");
        }
        long guests = core.query(engine -> engine.accounts().stream()
                .filter(account -> account.kind() == AccountKind.GUEST).count()).join();
        if (guests >= settings.maxActive()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "FULL",
                    "The demo is full right now. Please try again in a few minutes.");
        }
        Result result;
        try {
            result = core.submit(new Command.OpenAccount(
                    AccountKind.GUEST, "guest", settings.cash(),
                    Collections.nCopies(Market.LISTINGS.size(), settings.shares()), settings.maxCommands())).join();
        } catch (CompletionException e) {
            throw new ExchangeUnavailableException("The exchange is changing its leader. Please try again.");
        }
        View.Account account = core.query(engine -> engine.account(result.sequence())).join();
        return new Opened(account, tokens.issue(account.id(), expiresAt(account)));
    }

    long expiresAt(View.Account account) {
        return account.openedAt() + settings.lifetime().toMillis();
    }

    /** The guest's account, if the request carries a valid cookie and the account still exists. */
    Optional<View.Account> find(HttpServletRequest request) {
        OptionalLong id = accountId(request.getCookies());
        return id.isEmpty()
                ? Optional.empty()
                : Optional.ofNullable(core.query(engine -> engine.account(id.getAsLong())).join());
    }

    /** The signed-in account ID. The engine still checks that the account exists. */
    public long require(HttpServletRequest request) {
        return accountId(request.getCookies()).orElseThrow(Sessions::expired);
    }

    public OptionalLong accountId(Cookie[] cookies) {
        return cookies == null
                ? OptionalLong.empty()
                : Arrays.stream(cookies)
                        .filter(cookie -> cookie.getName().equals(COOKIE))
                        .map(cookie -> tokens.verify(cookie.getValue(), System.currentTimeMillis()))
                        .filter(OptionalLong::isPresent)
                        .findFirst()
                        .orElse(OptionalLong.empty());
    }

    /** For clients that cannot send cookies: the account a session token belongs to. */
    public OptionalLong accountId(String token) {
        return tokens.verify(token, System.currentTimeMillis());
    }

    public static ApiException expired() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "NO_SESSION",
                "Your guest session has ended. Start a new one to keep trading.");
    }

    @Scheduled(fixedDelay = 15_000)
    public void closeExpired() {
        if (!core.leads()) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            List<View.Account> expired = core.query(engine -> engine.accounts().stream()
                    .filter(account -> account.kind() == AccountKind.GUEST && expiresAt(account) <= now)
                    .toList()).join();
            expired.forEach(account -> core.submit(new Command.CloseAccount(account.id())));
        } catch (RuntimeException e) {
            log.warn("Could not expire guests, will try again: {}", e.getMessage());
        }
    }
}
