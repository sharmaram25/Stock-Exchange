package exchange.browser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Random;
import org.teavm.jso.JSExport;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/** The functions the web worker calls. Every request answers with JSON holding a status and a body. */
public final class Main {
    /** A file opened with the browser's synchronous access handle. */
    public interface BrowserFile extends JSObject {
        double size();

        /** The bytes at a position, fewer at the end of the file. */
        Int8Array read(double position, int length);

        void append(Int8Array bytes);

        void truncate(double size);

        void flush();
    }

    @JSFunctor
    public interface Page extends JSObject {
        void send(String message);
    }

    private static LocalExchange exchange;

    private Main() {}

    public static void main(String[] args) {}

    @JSExport
    public static void start(BrowserFile file, String processId, Page page) throws IOException {
        exchange = new LocalExchange(new FileStorage(file), processId, System::currentTimeMillis, page::send, new Random());
    }

    @JSExport
    public static void connect() {
        exchange.connect();
    }

    @JSExport
    public static void tick() throws IOException {
        exchange.tick();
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
    public static String join() throws IOException {
        return exchange.join();
    }

    @JSExport
    public static String place(String key, String symbol, String side, String type, double price, double quantity)
            throws IOException {
        return exchange.place(key, symbol, side, type, (long) price, (long) quantity);
    }

    @JSExport
    public static String cancel(String key, double order) throws IOException {
        return exchange.cancel(key, (long) order);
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

    private record FileStorage(BrowserFile file) implements LocalExchange.Storage {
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
        public void flush() {
            file.flush();
        }
    }
}
