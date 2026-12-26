package exchange.server.history;

import exchange.server.ApiException;
import exchange.server.Market;
import exchange.server.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reads PostgreSQL, which may be slightly behind the exchange. */
@RestController
class HistoryController {
    private static final int CANDLES = 240;

    record Candle(long time, long open, long high, long low, long close, long volume) {}

    record PastOrder(long id, String symbol, String side, String type, long price, long quantity, long filled,
            long filledValue, String status, String reason, long time) {}

    private final JdbcClient jdbc;
    private final Sessions sessions;

    HistoryController(JdbcClient jdbc, Sessions sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    /** @param seconds candle length; a multiple of 15 */
    @GetMapping("/api/candles/{symbol}")
    List<Candle> candles(@PathVariable String symbol, @RequestParam(defaultValue = "60") int seconds) {
        int instrument = Market.instrument(symbol);
        if (instrument < 0 || seconds < 15 || seconds > 3_600 || seconds % 15 != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Unknown symbol or interval.");
        }
        long millis = seconds * 1_000L;
        return jdbc.sql("""
                        SELECT starts_at - starts_at % :millis AS time,
                               (array_agg(open ORDER BY starts_at))[1] AS open,
                               max(high) AS high,
                               min(low) AS low,
                               (array_agg(close ORDER BY starts_at DESC))[1] AS close,
                               sum(volume)::bigint AS volume
                        FROM candle
                        WHERE instrument = :instrument AND starts_at >= :since
                        GROUP BY 1 ORDER BY 1
                        """)
                .param("millis", millis)
                .param("instrument", instrument)
                .param("since", System.currentTimeMillis() - millis * CANDLES)
                .query(Candle.class)
                .list();
    }

    @GetMapping("/api/orders")
    List<PastOrder> orders(HttpServletRequest request) {
        return jdbc.sql("""
                        SELECT o.* FROM guest_order o
                        WHERE o.account_id = ? ORDER BY o.order_id DESC LIMIT 100
                        """)
                .param(sessions.require(request))
                .query((row, n) -> new PastOrder(
                        row.getLong("order_id"), Market.LISTINGS.get(row.getInt("instrument")).symbol(),
                        row.getString("side"), row.getString("type"), row.getLong("price"), row.getLong("quantity"),
                        row.getLong("filled"), row.getLong("filled_value"), row.getString("status"),
                        row.getString("reason"), row.getLong("created_at")))
                .list();
    }
}
