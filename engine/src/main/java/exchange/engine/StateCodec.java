package exchange.engine;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Writes the complete engine state in one fixed order. These bytes are both the snapshot body and the
 * input of the state hash, so equal states always have equal hashes.
 */
public final class StateCodec {
    private StateCodec() {}

    public static byte[] write(Engine engine) {
        BinaryWriter out = new BinaryWriter();
        out.putLong(engine.lastSequence).putLong(engine.lastTimestamp).putLong(engine.cashIssued);

        out.putInt(engine.instruments.size());
        for (Engine.Instrument instrument : engine.instruments) {
            out.putString(instrument.symbol).putString(instrument.name).putLong(instrument.issued)
                    .putLong(instrument.lastPrice).putInt(instrument.bandBasisPoints)
                    .putLong(instrument.auctionMillis).putLong(instrument.referencePrice)
                    .putLong(instrument.referenceSince).putLong(instrument.auctionEnds);
        }

        out.putInt(engine.accounts.size());
        for (Account account : engine.accounts.values()) {
            writeAccount(account, engine.instruments.size(), out);
        }

        for (Engine.Instrument instrument : engine.instruments) {
            for (Side side : Side.values()) {
                out.putInt(instrument.book.side(side).values().stream().mapToInt(level -> level.orders).sum());
                for (PriceLevel level : instrument.book.side(side).values()) {
                    for (Order order = level.first; order != null; order = order.next) {
                        out.putLong(order.id).putLong(order.account.id).putLong(order.price)
                                .putLong(order.quantity).putLong(order.remaining);
                    }
                }
            }
        }
        return out.toByteArray();
    }

    public static Engine read(byte[] state) {
        ByteBuffer in = ByteBuffer.wrap(state);
        Engine engine = new Engine();
        engine.lastSequence = in.getLong();
        engine.lastTimestamp = in.getLong();
        engine.cashIssued = in.getLong();

        int instruments = in.getInt();
        for (int i = 0; i < instruments; i++) {
            String symbol = BinaryWriter.getString(in);
            String name = BinaryWriter.getString(in);
            long issued = in.getLong();
            long lastPrice = in.getLong();
            var instrument = new Engine.Instrument(symbol, name, in.getInt(), in.getLong());
            instrument.issued = issued;
            instrument.lastPrice = lastPrice;
            instrument.referencePrice = in.getLong();
            instrument.referenceSince = in.getLong();
            instrument.auctionEnds = in.getLong();
            engine.instruments.add(instrument);
        }

        int accounts = in.getInt();
        for (int i = 0; i < accounts; i++) {
            Account account = readAccount(in, instruments);
            engine.accounts.put(account.id, account);
        }

        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < instruments; i++) {
            for (Side side : Side.values()) {
                int count = in.getInt();
                for (int n = 0; n < count; n++) {
                    Order order = new Order(
                            in.getLong(), engine.accounts.get(in.getLong()), i, side,
                            in.getLong(), in.getLong(), in.getLong());
                    engine.instruments.get(i).book.add(order);
                    orders.add(order);
                }
            }
        }
        // The book lists orders by price; accounts list theirs by placement.
        orders.sort(Comparator.comparingLong(Order::id));
        orders.forEach(order -> order.account.openOrders.put(order.id, order));

        if (in.hasRemaining()) {
            throw new IllegalArgumentException(in.remaining() + " unexpected bytes after engine state");
        }
        return engine;
    }

    /** SHA-256 of the state, in hex. */
    public static String hash(Engine engine) {
        return HexFormat.of().formatHex(sha256(write(engine)));
    }

    public static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK must provide SHA-256", e);
        }
    }

    private static void writeAccount(Account account, int instruments, BinaryWriter out) {
        out.putLong(account.id).putByte(CommandCodec.code(account.kind)).putString(account.name);
        out.putLong(account.openedAt).putInt(account.keyLimit).putLong(account.cash).putLong(account.reservedCash);
        for (int i = 0; i < instruments; i++) {
            out.putLong(account.shares(i)).putLong(account.reservedShares(i));
        }
        out.putInt(account.results.size());
        for (Account.Remembered remembered : account.results.values()) {
            CommandCodec.write(remembered.command(), out);
            Result result = remembered.result();
            out.putLong(result.sequence()).putByte(result.accepted() ? 1 : 0).putString(result.reason().name());
            out.putLong(result.filledQuantity()).putLong(result.filledValue()).putLong(result.restingQuantity());
        }
    }

    private static Account readAccount(ByteBuffer in, int instruments) {
        Account account = new Account(
                in.getLong(), CommandCodec.accountKind(in.get()), BinaryWriter.getString(in), in.getLong(), in.getInt());
        account.cash = in.getLong();
        account.reservedCash = in.getLong();
        for (int i = 0; i < instruments; i++) {
            account.addShares(i, in.getLong());
            account.addReservedShares(i, in.getLong());
        }
        int results = in.getInt();
        for (int i = 0; i < results; i++) {
            var command = (Command.Trader) CommandCodec.read(in);
            Result result = new Result(
                    in.getLong(), in.get() == 1, Reason.valueOf(BinaryWriter.getString(in)),
                    in.getLong(), in.getLong(), in.getLong());
            account.results.put(command.key(), new Account.Remembered(command, result));
        }
        return account;
    }
}
