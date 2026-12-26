package exchange.server.trading;

import exchange.core.ExchangeCore;
import exchange.engine.Command;
import exchange.engine.OrderType;
import exchange.engine.Reason;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.server.ApiException;
import exchange.server.ExchangeSettings;
import exchange.market.Market;
import exchange.market.OrderRules;
import exchange.server.session.RateLimiter;
import exchange.server.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Every request needs an Idempotency-Key header (a UUID); repeating a request with its key is always safe. */
@RestController
@RequestMapping("/api/orders")
class OrderController {
    /** @param price in ticks; leave out for market orders */
    record NewOrder(String symbol, Side side, OrderType type, Long price, long quantity) {}

    /** @param filledValue total of price x quantity over the immediate fills, in ticks */
    record Accepted(long orderId, long filledQuantity, long filledValue, long restingQuantity, Reason reason) {}

    private static final String KEY = "Idempotency-Key";

    private final ExchangeCore core;
    private final Sessions sessions;
    private final RateLimiter limiter;

    OrderController(ExchangeCore core, Sessions sessions, ExchangeSettings settings) {
        this.core = core;
        this.sessions = sessions;
        int perSecond = settings.guest().ordersPerSecond();
        this.limiter = new RateLimiter(perSecond * 2, perSecond, System::nanoTime);
    }

    @PostMapping
    Accepted place(HttpServletRequest request, @RequestHeader(KEY) UUID key, @RequestBody NewOrder order) {
        long account = authorize(request);
        int instrument = Market.instrument(order.symbol());
        if (instrument < 0 || order.side() == null || order.type() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Choose a listed symbol, side and type.");
        }
        long price = order.price() == null ? 0 : order.price();
        if (order.type() == OrderType.LIMIT && !OrderRules.allowsPrice(instrument, price)) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_CONTENT, "PRICE_OUT_OF_RANGE", OrderRules.priceRange(instrument));
        }
        return execute(new Command.PlaceOrder(
                account, key, instrument, order.side(), order.type(), price, order.quantity()));
    }

    @DeleteMapping("/{id}")
    Accepted cancel(HttpServletRequest request, @RequestHeader(KEY) UUID key, @PathVariable long id) {
        return execute(new Command.CancelOrder(authorize(request), key, id));
    }

    private long authorize(HttpServletRequest request) {
        long account = sessions.require(request);
        if (!limiter.allow(Long.toString(account))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "You are sending orders too quickly. Please slow down.");
        }
        return account;
    }

    private Accepted execute(Command.Trader command) {
        Result result;
        try {
            result = core.submit(command).get(5, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException e) {
            throw unknownOutcome();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unknownOutcome();
        }
        if (result.accepted()) {
            return new Accepted(
                    result.sequence(), result.filledQuantity(), result.filledValue(), result.restingQuantity(),
                    result.reason());
        }
        throw switch (result.reason()) {
            case UNKNOWN_ACCOUNT -> Sessions.expired();
            case UNKNOWN_ORDER -> new ApiException(HttpStatus.NOT_FOUND, result.reason().name(), OrderRules.explain(result.reason()));
            default -> new ApiException(
                    HttpStatus.UNPROCESSABLE_CONTENT, result.reason().name(), OrderRules.explain(result.reason()));
        };
    }

    private static ApiException unknownOutcome() {
        return new ApiException(HttpStatus.GATEWAY_TIMEOUT, "UNKNOWN_OUTCOME",
                "No answer from the exchange. Retry with the same key to learn what happened.");
    }
}
