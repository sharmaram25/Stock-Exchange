package exchange.server.live;

import exchange.engine.Side;
import exchange.log.DataDirectory;
import java.util.List;

/**
 * What the server sends over the WebSocket. {@code previous} and {@code sequence} chain the updates: if
 * {@code previous} is not the sequence a client last saw, it has missed something and must ask to resync.
 */
final class Messages {
    private Messages() {}

    /** @param quantity new total at this price; 0 means the level is gone */
    record Level(long price, long quantity, int orders) {}

    record Trade(long id, int instrument, long price, long quantity, Side takerSide, long time) {}

    record Book(int instrument, String symbol, String name, long lastPrice, long openingPrice,
            List<Level> bids, List<Level> asks) {}

    /** The full public state, plus which server process this is and how it recovered. */
    record Snapshot(String type, long sequence, String processId, DataDirectory.Report recovery,
            List<Book> books, List<Trade> trades) {}

    record LevelChange(int instrument, Side side, long price, long quantity, int orders) {}

    record Update(String type, long previous, long sequence, List<LevelChange> levels, List<Trade> trades) {}

    /** Sent when nothing changes, so that clients can tell a quiet market from a dead connection. */
    record Heartbeat(String type, long sequence) {}

    record Holding(long available, long reserved) {}

    record OpenOrder(long id, int instrument, Side side, long price, long quantity, long remaining) {}

    record Fill(long tradeId, long order, int instrument, Side side, long price, long quantity, long time) {}

    /** Always the account's complete state, never a change, so a later one replaces an earlier one. */
    record Account(String type, long account, long sequence, long cash, long reservedCash,
            List<Holding> holdings, List<OpenOrder> orders, List<Fill> fills) {}

    record AccountClosed(String type) {}

    record Crashing(String type, long sequence, String hash) {}
}
