package exchange.browser;

import exchange.core.ClusterStatus;
import exchange.log.DataDirectory;
import exchange.market.Messages;
import java.util.List;
import java.util.function.Function;

/**
 * The messages of {@link Messages} as JSON. Written by hand because the compiled engine carries no
 * reflection; a test compares every message with what the server's JSON library produces.
 */
final class Json {
    private final StringBuilder out = new StringBuilder("{");

    private Json() {}

    static Json object() {
        return new Json();
    }

    Json put(String name, long value) {
        return raw(name, Long.toString(value));
    }

    Json put(String name, boolean value) {
        return raw(name, Boolean.toString(value));
    }

    Json put(String name, Enum<?> value) {
        return put(name, value == null ? null : value.name());
    }

    Json put(String name, String value) {
        return raw(name, value == null ? "null" : quote(value));
    }

    Json raw(String name, String json) {
        if (out.length() > 1) {
            out.append(',');
        }
        out.append(quote(name)).append(':').append(json);
        return this;
    }

    String end() {
        return out.append('}').toString();
    }

    static <T> String array(List<T> items, Function<T, String> encode) {
        StringBuilder array = new StringBuilder("[");
        for (T item : items) {
            array.append(array.length() > 1 ? "," : "").append(encode.apply(item));
        }
        return array.append(']').toString();
    }

    static String quote(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (c < ' ') {
                quoted.append("\\u00").append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 15, 16));
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }

    // ---------------------------------------------------------------- messages

    static String of(Messages.Snapshot m) {
        return object().put("type", m.type()).put("sequence", m.sequence()).put("processId", m.processId())
                .put("machine", m.machine()).put("term", m.term()).raw("recovery", of(m.recovery())).raw("books", array(m.books(), Json::of))
                .raw("trades", array(m.trades(), Json::of)).end();
    }

    static String of(DataDirectory.Report r) {
        // Whole hundredths, because number formatting differs between platforms.
        long hundredths = Math.round(r.millis() * 100);
        return object().put("snapshotSequence", r.snapshotSequence()).put("lastSequence", r.lastSequence())
                .put("replayed", r.replayed()).put("truncatedBytes", r.truncatedBytes()).put("logBytes", r.logBytes())
                .raw("millis", hundredths / 100 + "." + hundredths / 10 % 10 + hundredths % 10)
                .put("hash", r.hash()).end();
    }

    static String of(ClusterStatus c) {
        return object().put("self", c.self()).put("role", c.role()).put("leads", c.leads()).put("term", c.term())
                .put("leader", c.leader()).put("logBytes", c.logBytes()).put("sequence", c.sequence())
                .raw("others", array(c.others(), o -> object().put("id", o.id()).put("reachable", o.reachable())
                        .put("behind", o.behind()).end())).end();
    }

    static String of(Messages.Book b) {
        return object().put("instrument", b.instrument()).put("symbol", b.symbol()).put("name", b.name())
                .put("lastPrice", b.lastPrice()).put("openingPrice", b.openingPrice())
                .raw("bids", array(b.bids(), Json::of)).raw("asks", array(b.asks(), Json::of))
                .raw("halt", b.halt() == null ? "null" : of(b.halt())).end();
    }

    static String of(Messages.Halt h) {
        return object().put("instrument", h.instrument()).put("ends", h.ends()).put("price", h.price())
                .put("quantity", h.quantity()).end();
    }

    static String of(Messages.Level l) {
        return object().put("price", l.price()).put("quantity", l.quantity()).put("orders", l.orders()).end();
    }

    static String of(Messages.Trade t) {
        return object().put("id", t.id()).put("instrument", t.instrument()).put("price", t.price())
                .put("quantity", t.quantity()).put("takerSide", t.takerSide()).put("time", t.time()).end();
    }

    static String of(Messages.LevelChange l) {
        return object().put("instrument", l.instrument()).put("side", l.side()).put("price", l.price())
                .put("quantity", l.quantity()).put("orders", l.orders()).end();
    }

    static String of(Messages.Update m) {
        return object().put("type", m.type()).put("previous", m.previous()).put("sequence", m.sequence())
                .raw("levels", array(m.levels(), Json::of)).raw("trades", array(m.trades(), Json::of))
                .raw("halts", array(m.halts(), Json::of)).end();
    }

    static String of(Messages.Account m) {
        return object().put("type", m.type()).put("account", m.account()).put("sequence", m.sequence())
                .put("cash", m.cash()).put("reservedCash", m.reservedCash())
                .raw("holdings", array(m.holdings(), h ->
                        object().put("available", h.available()).put("reserved", h.reserved()).end()))
                .raw("orders", array(m.orders(), o -> object().put("id", o.id()).put("instrument", o.instrument())
                        .put("side", o.side()).put("price", o.price()).put("quantity", o.quantity())
                        .put("remaining", o.remaining()).end()))
                .raw("fills", array(m.fills(), f -> object().put("tradeId", f.tradeId()).put("order", f.order())
                        .put("instrument", f.instrument()).put("side", f.side()).put("price", f.price())
                        .put("quantity", f.quantity()).put("time", f.time()).end())).end();
    }

    static String of(Messages.AccountClosed m) {
        return object().put("type", m.type()).end();
    }

    static String of(Messages.Heartbeat m) {
        return object().put("type", m.type()).put("sequence", m.sequence()).end();
    }

    static String of(Messages.Crashing m) {
        return object().put("type", m.type()).put("sequence", m.sequence()).put("hash", m.hash()).end();
    }

    static String of(Messages.Moment m) {
        return object().put("sequence", m.sequence()).put("earliest", m.earliest()).put("latest", m.latest())
                .put("time", m.time()).raw("command", m.command() == null ? "null" : of(m.command()))
                .raw("book", of(m.book())).raw("changed", array(m.changed(), Json::of))
                .raw("trades", array(m.trades(), Json::of)).put("hash", m.hash()).end();
    }

    static String of(Messages.Step s) {
        return object().put("kind", s.kind()).put("who", s.who()).put("symbol", s.symbol()).put("side", s.side())
                .put("type", s.type()).put("price", s.price()).put("quantity", s.quantity()).put("order", s.order())
                .put("accepted", s.accepted()).put("reason", s.reason()).put("filled", s.filled())
                .put("resting", s.resting()).end();
    }
}
