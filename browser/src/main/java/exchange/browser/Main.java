package exchange.browser;

import exchange.log.LogStore;
import exchange.raft.Message;
import exchange.raft.Raft;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.teavm.jso.JSExport;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/** The functions the web worker calls. Every request answers with JSON holding a status and a body. */
public final class Main {
    private static final int HEARTBEATS_PER_ELECTION = 8;
    private static final int BLOCK_BYTES = 1 << 18;

    /** A file opened with the browser's synchronous access handle. */
    public interface BrowserFile extends JSObject {
        double size();

        /** The bytes at a position, fewer at the end of the file. */
        Int8Array read(double position, int length);

        void append(Int8Array bytes);

        void truncate(double size);

        void flush();
    }

    /** The worker around this machine. */
    public interface Host extends JSObject {
        void message(String json);

        void reply(int request, String json);

        void status(String json);

        /** Carries a message to another machine, or loses it. */
        void send(int to, Int8Array message);
    }

    private static LocalExchange exchange;

    private Main() {}

    public static void main(String[] args) {}

    /** @param size how many machines there are; 1 to run alone */
    @JSExport
    public static void start(BrowserFile log, BrowserFile votes, int self, int size, int electionMillis,
            String processId, Host host) throws IOException {
        List<Integer> others = new ArrayList<>();
        for (int id = 1; id <= size; id++) {
            if (id != self) {
                others.add(id);
            }
        }
        Raft.Settings settings = size == 1 ? Raft.Settings.ALONE
                : new Raft.Settings(self, others, electionMillis, electionMillis / HEARTBEATS_PER_ELECTION, BLOCK_BYTES);
        exchange = new LocalExchange(settings, new FileStorage(log), new VoteLog(new FileStorage(votes)),
                (to, message) -> host.send(to, Int8Array.copyFromJavaArray(Message.encode(message))),
                processId, System::currentTimeMillis, () -> System.nanoTime() / 1_000_000,
                new LocalExchange.Page() {
                    @Override
                    public void message(String json) {
                        host.message(json);
                    }

                    @Override
                    public void reply(int request, String json) {
                        host.reply(request, json);
                    }

                    @Override
                    public void status(String json) {
                        host.status(json);
                    }
                }, new Random());
    }

    /** Returns whether it should be called again at once. */
    @JSExport
    public static boolean wake() throws IOException {
        exchange.wake();
        return exchange.isBehind();
    }

    @JSExport
    public static void stand() throws IOException {
        exchange.stand();
    }

    /** Returns whether {@link #wake} should be called at once. */
    @JSExport
    public static boolean receive(Int8Array message) throws IOException {
        exchange.receive(message.copyToJavaArray());
        return exchange.isBehind();
    }

    @JSExport
    public static void trade() throws IOException {
        exchange.trade();
    }

    @JSExport
    public static void connect() {
        exchange.connect();
    }

    @JSExport
    public static void announceCrash() {
        exchange.announceCrash();
    }

    @JSExport
    public static String session() {
        return exchange.session();
    }

    @JSExport
    public static void join(int request) throws IOException {
        exchange.join(request);
    }

    @JSExport
    public static void place(int request, String key, String symbol, String side, String type, double price,
            double quantity) throws IOException {
        exchange.place(request, key, symbol, side, type, (long) price, (long) quantity);
    }

    @JSExport
    public static void cancel(int request, String key, double order) throws IOException {
        exchange.cancel(request, key, (long) order);
    }

    @JSExport
    public static String orders() {
        return exchange.orders();
    }

    @JSExport
    public static String candles(String symbol, int seconds) {
        return exchange.candles(symbol, seconds);
    }

    @JSExport
    public static String system() {
        return exchange.system();
    }

    @JSExport
    public static String moment(double sequence, int instrument) throws IOException {
        return exchange.moment((long) sequence, instrument);
    }

    private record FileStorage(BrowserFile file) implements LogStore {
        @Override
        public int read(ByteBuffer into, long position) {
            byte[] bytes = file.read(position, into.remaining()).copyToJavaArray();
            into.put(bytes);
            return bytes.length == 0 ? -1 : bytes.length;
        }

        @Override
        public long size() {
            return (long) file.size();
        }

        @Override
        public void append(ByteBuffer bytes) {
            byte[] copy = new byte[bytes.remaining()];
            bytes.get(copy);
            file.append(Int8Array.copyFromJavaArray(copy));
        }

        @Override
        public void truncate(long size) {
            file.truncate(size);
        }

        @Override
        public void sync() {
            file.flush();
        }
    }
}
