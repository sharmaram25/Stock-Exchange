package exchange.log;

import java.io.IOException;
import java.nio.ByteBuffer;

/** A run of whole records, as it travels between machines: exactly the bytes that are in the log. */
public final class LogBlock {
    public static final byte[] EMPTY = new byte[0];

    private LogBlock() {}

    /**
     * Reads the whole records from {@code from} on that fit into {@code most} bytes, but at least one.
     *
     * @param end where the readable part of the log ends, after a whole record
     */
    public static byte[] read(LogSource log, long from, long end, int most) throws IOException {
        byte[] bytes = bytes(log, from, (int) Math.min(Math.max(most, LogFormat.HEADER), end - from));
        if (from + bytes.length == end) {
            return bytes;
        }
        int whole = boundary(bytes, bytes.length);
        if (whole == 0) {
            return bytes(log, from, size(bytes, 0));
        }
        return java.util.Arrays.copyOf(bytes, whole);
    }

    public static byte[] bytes(LogSource log, long from, int length) throws IOException {
        ByteBuffer into = ByteBuffer.allocate(length);
        while (into.hasRemaining()) {
            if (log.read(into, from + into.position()) < 0) {
                throw new IOException("The log ends before byte " + (from + length));
            }
        }
        return into.array();
    }

    /** The last boundary between records at or before this index. */
    public static int boundary(byte[] records, int index) {
        int at = 0;
        while (at + LogFormat.HEADER <= records.length && at + size(records, at) <= index) {
            at += size(records, at);
        }
        return at;
    }

    /** The sequence number of the record that begins at this index. */
    public static long sequence(byte[] records, int index) {
        return ByteBuffer.wrap(records).getLong(index + 4);
    }

    private static int size(byte[] records, int index) {
        return LogFormat.HEADER + ByteBuffer.wrap(records).getInt(index) + LogFormat.TRAILER;
    }
}
