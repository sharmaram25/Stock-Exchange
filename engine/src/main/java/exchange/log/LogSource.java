package exchange.log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Bytes a log can be read from: a file on the server, browser storage in the browser edition. */
public interface LogSource extends Closeable {
    /** Reads up to {@code into.remaining()} bytes, or returns -1 at the end, like a file channel. */
    int read(ByteBuffer into, long position) throws IOException;

    @Override
    default void close() throws IOException {}
}
