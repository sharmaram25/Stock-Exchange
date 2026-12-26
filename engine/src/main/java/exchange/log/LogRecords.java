package exchange.log;

import exchange.engine.BinaryWriter;
import exchange.engine.Command;
import exchange.engine.CommandCodec;
import java.nio.ByteBuffer;

/** Encodes commands as log records, ready to be written in one go. */
public final class LogRecords {
    private final BinaryWriter pending = new BinaryWriter();

    /** What every log starts with. */
    public static ByteBuffer fileHeader() {
        return ByteBuffer.allocate(LogFormat.FILE_HEADER).putInt(LogFormat.MAGIC).putInt(LogFormat.VERSION).flip();
    }

    public void append(long sequence, long timestamp, Command command) {
        int start = pending.size();
        pending.putInt(0).putLong(sequence).putInt(0);
        int payload = pending.size();
        pending.putLong(timestamp);
        CommandCodec.write(command, pending);

        int length = pending.size() - payload;
        if (length > LogFormat.MAX_PAYLOAD) {
            throw new IllegalArgumentException("Command of " + length + " bytes is too large to log");
        }
        pending.setInt(start, length);
        pending.setInt(start + 12, LogFormat.crc(pending.view(start, start + 12)));
        pending.putInt(LogFormat.crc(pending.view(start, pending.size())));
    }

    public int size() {
        return pending.size();
    }

    /** Everything appended since the last {@link #clear()}. Only valid until the next append. */
    public ByteBuffer bytes() {
        return pending.view(0, pending.size());
    }

    public void clear() {
        pending.clear();
    }
}
