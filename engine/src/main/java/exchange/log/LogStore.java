package exchange.log;

import java.io.IOException;
import java.nio.ByteBuffer;

/** A log that can be written too. Nothing in it is safe before {@link #sync()} has returned. */
public interface LogStore extends LogSource {
    long size() throws IOException;

    /** Writes at the end. */
    void append(ByteBuffer records) throws IOException;

    void truncate(long size) throws IOException;

    /**
     * Makes everything durable, in particular the latest appends and truncations. If this throws, the log
     * must not be used again: after a failed fsync the operating system may already have dropped the data,
     * so a retry proves nothing.
     */
    void sync() throws IOException;
}
