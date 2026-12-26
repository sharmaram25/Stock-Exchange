package exchange.engine;

import exchange.engine.Command.BeginTerm;
import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.CloseAccount;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.Command.Reopen;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Commands as bytes. The type and enum codes are part of the log format: never renumber them, and bump
 * the log's format version if a layout changes.
 */
public final class CommandCodec {
    private static final int LIST_INSTRUMENT = 1;
    private static final int OPEN_ACCOUNT = 2;
    private static final int CLOSE_ACCOUNT = 3;
    private static final int PLACE_ORDER = 4;
    private static final int CANCEL_ORDER = 5;
    private static final int REOPEN = 6;
    private static final int BEGIN_TERM = 7;

    private CommandCodec() {}

    public static void write(Command command, BinaryWriter out) {
        switch (command) {
            case ListInstrument c -> out.putByte(LIST_INSTRUMENT).putString(c.symbol()).putString(c.name())
                    .putLong(c.referencePrice()).putInt(c.bandBasisPoints()).putLong(c.auctionMillis());
            case BeginTerm c -> out.putByte(BEGIN_TERM).putLong(c.term()).putInt(c.leader());
            case Reopen c -> out.putByte(REOPEN).putInt(c.instrument());
            case OpenAccount c -> {
                out.putByte(OPEN_ACCOUNT).putByte(code(c.kind())).putString(c.name()).putLong(c.cash());
                out.putInt(c.keyLimit()).putInt(c.holdings().size());
                c.holdings().forEach(out::putLong);
            }
            case CloseAccount c -> out.putByte(CLOSE_ACCOUNT).putLong(c.account());
            case PlaceOrder c -> out.putByte(PLACE_ORDER).putLong(c.account()).putUuid(c.key())
                    .putInt(c.instrument()).putByte(code(c.side())).putByte(code(c.type()))
                    .putLong(c.price()).putLong(c.quantity());
            case CancelOrder c -> out.putByte(CANCEL_ORDER).putLong(c.account()).putUuid(c.key()).putLong(c.order());
        }
    }

    public static Command read(ByteBuffer in) {
        int type = in.get();
        return switch (type) {
            case LIST_INSTRUMENT -> new ListInstrument(
                    BinaryWriter.getString(in), BinaryWriter.getString(in), in.getLong(), in.getInt(), in.getLong());
            case BEGIN_TERM -> new BeginTerm(in.getLong(), in.getInt());
            case REOPEN -> new Reopen(in.getInt());
            case OPEN_ACCOUNT -> {
                AccountKind kind = accountKind(in.get());
                String name = BinaryWriter.getString(in);
                long cash = in.getLong();
                int keyLimit = in.getInt();
                int count = in.getInt();
                List<Long> holdings = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    holdings.add(in.getLong());
                }
                yield new OpenAccount(kind, name, cash, holdings, keyLimit);
            }
            case CLOSE_ACCOUNT -> new CloseAccount(in.getLong());
            case PLACE_ORDER -> {
                long account = in.getLong();
                UUID key = BinaryWriter.getUuid(in);
                yield new PlaceOrder(
                        account, key, in.getInt(), side(in.get()), orderType(in.get()), in.getLong(), in.getLong());
            }
            case CANCEL_ORDER -> new CancelOrder(in.getLong(), BinaryWriter.getUuid(in), in.getLong());
            default -> throw new IllegalArgumentException("Unknown command type " + type);
        };
    }

    /** The term, if the bytes that follow are a {@link BeginTerm}, or else 0. Consumes nothing. */
    public static long begunTerm(ByteBuffer in) {
        return in.get(in.position()) == BEGIN_TERM ? in.getLong(in.position() + 1) : 0;
    }

    // Explicit codes rather than ordinal(), so reordering an enum cannot change the meaning of old logs.

    static int code(Side side) {
        return switch (side) {
            case BUY -> 1;
            case SELL -> 2;
        };
    }

    static Side side(int code) {
        return switch (code) {
            case 1 -> Side.BUY;
            case 2 -> Side.SELL;
            default -> throw new IllegalArgumentException("Unknown side " + code);
        };
    }

    private static int code(OrderType type) {
        return switch (type) {
            case LIMIT -> 1;
            case MARKET -> 2;
        };
    }

    private static OrderType orderType(int code) {
        return switch (code) {
            case 1 -> OrderType.LIMIT;
            case 2 -> OrderType.MARKET;
            default -> throw new IllegalArgumentException("Unknown order type " + code);
        };
    }

    static int code(AccountKind kind) {
        return switch (kind) {
            case GUEST -> 1;
            case BOT -> 2;
        };
    }

    static AccountKind accountKind(int code) {
        return switch (code) {
            case 1 -> AccountKind.GUEST;
            case 2 -> AccountKind.BOT;
            default -> throw new IllegalArgumentException("Unknown account kind " + code);
        };
    }
}
