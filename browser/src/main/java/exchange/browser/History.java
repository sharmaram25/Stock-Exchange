package exchange.browser;

import exchange.engine.AccountKind;
import exchange.engine.Event;
import exchange.engine.Reason;
import exchange.market.Market;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Candles and the guest's past orders, built from events: what PostgreSQL holds on the server. */
final class History {
    private static final long CANDLE_MILLIS = 5_000;
    private static final int CANDLES = 240;

    record Candle(long time, long open, long high, long low, long close, long volume) {
        Candle with(Candle next) {
            return new Candle(time, open, Math.max(high, next.high), Math.min(low, next.low), next.close,
                    volume + next.volume);
        }
    }

    private static final class PastOrder {
        Event.OrderAccepted placed;
        long time;
        long filled;
        long filledValue;
        String status = "OPEN";
        Reason reason;
    }

    private final List<TreeMap<Long, Candle>> candles = new ArrayList<>();
    private final Map<Long, PastOrder> orders = new LinkedHashMap<>();
    private long guest = -1;

    History() {
        Market.LISTINGS.forEach(listing -> candles.add(new TreeMap<>()));
    }

    void add(long time, List<Event> events) {
        for (Event event : events) {
            switch (event) {
                case Event.AccountOpened e when e.kind() == AccountKind.GUEST -> {
                    guest = e.account();
                    orders.clear();
                }
                case Event.OrderAccepted e when e.account() == guest -> {
                    PastOrder order = new PastOrder();
                    order.placed = e;
                    order.time = time;
                    orders.put(e.order(), order);
                }
                case Event.OrderCancelled e when orders.containsKey(e.order()) -> {
                    PastOrder order = orders.get(e.order());
                    order.status = "CANCELLED";
                    order.reason = e.reason();
                }
                case Event.Trade e -> {
                    long start = time - time % CANDLE_MILLIS;
                    candles.get(e.instrument()).merge(start,
                            new Candle(start, e.price(), e.price(), e.price(), e.price(), e.quantity()), Candle::with);
                    fill(e.makerOrder(), e);
                    fill(e.takerOrder(), e);
                }
                default -> { }
            }
        }
    }

    private void fill(long id, Event.Trade trade) {
        PastOrder order = orders.get(id);
        if (order != null) {
            order.filled += trade.quantity();
            order.filledValue += trade.price() * trade.quantity();
            if (order.filled == order.placed.quantity()) {
                order.status = "FILLED";
            }
        }
    }

    String candles(int instrument, int seconds, long now) {
        long millis = seconds * 1_000L;
        TreeMap<Long, Candle> grouped = new TreeMap<>();
        candles.get(instrument).tailMap(now - millis * CANDLES, true).forEach((start, candle) -> {
            long time = start - start % millis;
            grouped.merge(time, new Candle(time, candle.open, candle.high, candle.low, candle.close, candle.volume),
                    Candle::with);
        });
        return Json.array(List.copyOf(grouped.values()), c -> Json.object().put("time", c.time).put("open", c.open)
                .put("high", c.high).put("low", c.low).put("close", c.close).put("volume", c.volume).end());
    }

    /** Newest first. */
    String orders() {
        List<PastOrder> newest = new ArrayList<>(orders.values());
        java.util.Collections.reverse(newest);
        return Json.array(newest.subList(0, Math.min(100, newest.size())), order -> {
            Event.OrderAccepted placed = order.placed;
            return Json.object().put("id", placed.order())
                    .put("symbol", Market.LISTINGS.get(placed.instrument()).symbol()).put("side", placed.side())
                    .put("type", placed.type()).put("price", placed.price()).put("quantity", placed.quantity())
                    .put("filled", order.filled).put("filledValue", order.filledValue).put("status", order.status)
                    .put("reason", order.reason).put("time", order.time).end();
        });
    }
}
