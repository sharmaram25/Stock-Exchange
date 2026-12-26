package exchange.market;

import exchange.engine.OrderType;
import exchange.engine.Reason;
import exchange.engine.Side;
import exchange.log.DataDirectory;
import java.util.List;

/**
 * What the server sends over the WebSocket. {@code previous} and {@code sequence} chain the updates: if
 * {@code previous} is not the sequence a client last saw, it has missed something and must ask to resync.
 */
public final class Messages {
    private Messages() {}

    /** @param quantity new total at this price; 0 means the level is gone */
    public record Level(long price, long quantity, int orders) {}

    public record Trade(long id, int instrument, long price, long quantity, Side takerSide, long time) {}

    /** @param halt null while the instrument trades normally */
    public record Book(int instrument, String symbol, String name, long lastPrice, long openingPrice,
            List<Level> bids, List<Level> asks, Halt halt) {}

    /**
     * A pause in trading, or the end of one.
     *
     * @param ends     when it may reopen, or 0 if it just did
     * @param price    where it would reopen with the orders so far
     * @param quantity how much would trade there; 0 if nothing crosses yet
     */
    public record Halt(int instrument, long ends, long price, long quantity) {}

    /**
     * The full public state, plus which process this is and how it recovered.
     *
     * @param machine the leader of the cluster, or 0 without a cluster
     * @param term    counts the elections
     */
    public record Snapshot(String type, long sequence, String processId, int machine, long term,
            DataDirectory.Report recovery, List<Book> books, List<Trade> trades) {}

    public record LevelChange(int instrument, Side side, long price, long quantity, int orders) {}

    public record Update(String type, long previous, long sequence, List<LevelChange> levels, List<Trade> trades,
            List<Halt> halts) {}

    /** Sent when nothing changes, so that clients can tell a quiet market from a dead connection. */
    public record Heartbeat(String type, long sequence) {}

    public record Holding(long available, long reserved) {}

    public record OpenOrder(long id, int instrument, Side side, long price, long quantity, long remaining) {}

    public record Fill(long tradeId, long order, int instrument, Side side, long price, long quantity, long time) {}

    /** Always the account's complete state, never a change, so a later one replaces an earlier one. */
    public record Account(String type, long account, long sequence, long cash, long reservedCash,
            List<Holding> holdings, List<OpenOrder> orders, List<Fill> fills) {}

    public record AccountClosed(String type) {}

    /**
     * The exchange as it was just after one command.
     *
     * @param earliest first sequence that can be asked for
     * @param command  null before the first command
     * @param book     the instrument the command was about, or else the one asked for
     * @param changed  price levels of that book the command changed
     */
    public record Moment(long sequence, long earliest, long latest, long time, Step command, Book book,
            List<LevelChange> changed, List<Trade> trades, String hash) {}

    /** What a command asked for and what became of it. Fields that do not apply are 0 or null. */
    public record Step(String kind, String who, String symbol, Side side, OrderType type, long price, long quantity,
            long order, boolean accepted, Reason reason, long filled, long resting) {}

    public record Crashing(String type, long sequence, String hash) {}
}
