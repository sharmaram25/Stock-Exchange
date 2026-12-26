package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import exchange.engine.OrderType;
import exchange.engine.Reason;
import exchange.engine.Side;
import exchange.log.DataDirectory;
import exchange.market.Messages;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The screen must not be able to tell the two editions apart. */
class JsonTest {
    private static final JsonMapper JSON = JsonMapper.shared();
    private static final DataDirectory.Report REPORT = new DataDirectory.Report(1, 2, 3, 4, 5, 6.25, "ab");
    private static final Messages.Level LEVEL = new Messages.Level(100, 5, 2);
    private static final Messages.Trade TRADE = new Messages.Trade(9, 0, 100, 5, Side.BUY, 77);
    private static final Messages.LevelChange CHANGE = new Messages.LevelChange(0, Side.SELL, 101, 0, 0);
    private static final Messages.Book BOOK =
            new Messages.Book(0, "A\"\\\n", "Näme", 100, 90, List.of(LEVEL, LEVEL), List.of(), null);
    private static final Messages.Halt HALT = new Messages.Halt(0, 5, 6, 7);

    @Test
    void sameAsTheServersLibrary() {
        same(new Messages.Snapshot("snapshot", 7, "p", 2, 5, REPORT, List.of(BOOK), List.of(TRADE)), Json::of);
        same(new Messages.Update("update", 6, 7, List.of(CHANGE, CHANGE), List.of(TRADE), List.of(HALT)), Json::of);
        same(new Messages.Book(0, "A", "B", 1, 2, List.of(), List.of(), HALT), Json::of);
        same(new Messages.Heartbeat("heartbeat", 7), Json::of);
        same(new Messages.Crashing("crashing", 7, "ff"), Json::of);
        same(new Messages.AccountClosed("accountClosed"), Json::of);
        same(new Messages.Account("account", 3, 7, 1, 2, List.of(new Messages.Holding(1, 2)),
                List.of(new Messages.OpenOrder(1, 0, Side.BUY, 2, 3, 4)),
                List.of(new Messages.Fill(1, 2, 0, Side.SELL, 3, 4, 5))), Json::of);
        same(new Messages.Moment(7, 0, 9, 77, new Messages.Step("PLACE", "you", "A", Side.BUY, OrderType.LIMIT,
                1, 2, 7, true, Reason.NONE, 1, 1), BOOK, List.of(CHANGE), List.of(TRADE), "ff"), Json::of);
        same(new Messages.Moment(0, 0, 9, 0, null, BOOK, List.of(), List.of(), "ff"), Json::of);
    }

    private static <T> void same(T message, java.util.function.Function<T, String> encode) {
        assertEquals(JSON.readTree(JSON.writeValueAsString(message)), JSON.readTree(encode.apply(message)));
    }
}
