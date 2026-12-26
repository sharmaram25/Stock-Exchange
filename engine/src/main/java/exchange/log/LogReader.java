package exchange.log;

import exchange.engine.BinaryWriter;
import exchange.engine.Command;
import exchange.engine.CommandCodec;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads and verifies records in order. A record that the file ends in the middle of is reported through
 * {@link #incompleteBytes()}; any other problem throws {@link CorruptDataException}.
 */
public final class LogReader implements Closeable {
    private final LogSource source;
    private ByteBuffer buffer = ByteBuffer.allocate(1 << 18).limit(0);
    private long offset;
    private long sequence;
    private long limit = Long.MAX_VALUE;
    private long incompleteBytes;
    private long timestamp;
    private ByteBuffer payload;

    private LogReader(LogSource source, long offset, long sequence) {
        this.source = source;
        this.offset = offset;
        this.sequence = sequence;
    }

    /** Opens the log at its first record. */
    public static LogReader open(Path file) throws IOException {
        return openAt(file, LogFormat.FILE_HEADER, 0);
    }

    /** Opens the log at a known record boundary, just after the record with sequence {@code after}. */
    public static LogReader openAt(Path file, long offset, long after) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            return over(source(channel), offset, after);
        } catch (IOException e) {
            channel.close();
            throw e;
        }
    }

    public static LogSource source(FileChannel channel) {
        return new LogSource() {
            @Override
            public int read(ByteBuffer into, long position) throws IOException {
                return channel.read(into, position);
            }

            @Override
            public void close() throws IOException {
                channel.close();
            }
        };
    }

    /** Reads records that are not in a log yet. {@code after} is the sequence before the first one. */
    public static LogReader block(byte[] records, long after) {
        return new LogReader((into, position) -> {
            int length = (int) Math.min(into.remaining(), records.length - position);
            if (length <= 0) {
                return -1;
            }
            into.put(records, (int) position, length);
            return length;
        }, 0, after);
    }

    /** Reads from a known record boundary, or from offset 0 for the first record. */
    public static LogReader over(LogSource source, long offset, long after) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(LogFormat.FILE_HEADER);
        while (header.hasRemaining() && source.read(header, header.position()) >= 0) {}
        header.flip();
        if (header.remaining() < LogFormat.FILE_HEADER
                || header.getInt() != LogFormat.MAGIC
                || header.getInt() != LogFormat.VERSION) {
            throw new CorruptDataException("Not a version " + LogFormat.VERSION + " command log");
        }
        return new LogReader(source, Math.max(offset, LogFormat.FILE_HEADER), after);
    }

    /**
     * Treats this offset as the end of the file for now. A reader following a live log uses it to stay
     * within the part that is known to be on disk.
     */
    public void limit(long offset) {
        limit = offset;
    }

    /** Moves to the next record. Returns false at the end of the file, or at the limit. */
    public boolean next() throws IOException {
        if (!fill(LogFormat.HEADER)) {
            incompleteBytes = buffer.remaining();
            return false;
        }
        int start = buffer.position();
        int length = buffer.getInt(start);
        long recordSequence = buffer.getLong(start + 4);
        if (LogFormat.crc(BinaryWriter.slice(buffer, start, 12)) != buffer.getInt(start + 12)) {
            throw corrupt("header checksum does not match");
        }
        if (length < 0 || length > LogFormat.MAX_PAYLOAD) {
            throw corrupt("impossible length " + length);
        }
        if (recordSequence != sequence + 1) {
            throw corrupt("expected sequence " + (sequence + 1) + " but found " + recordSequence);
        }
        int total = LogFormat.HEADER + length + LogFormat.TRAILER;
        if (!fill(total)) {
            incompleteBytes = buffer.remaining();
            return false;
        }
        start = buffer.position(); // fill may have moved the data
        int body = LogFormat.HEADER + length;
        if (LogFormat.crc(BinaryWriter.slice(buffer, start, body)) != buffer.getInt(start + body)) {
            throw corrupt("record checksum does not match");
        }
        payload = BinaryWriter.slice(buffer, start + LogFormat.HEADER, length);
        timestamp = payload.getLong();
        buffer.position(start + total);
        sequence = recordSequence;
        offset += total;
        return true;
    }

    public long sequence() {
        return sequence;
    }

    public long timestamp() {
        return timestamp;
    }

    /** Decodes the current record. Call at most once per record, before the next {@link #next()}. */
    public Command command() {
        return CommandCodec.read(payload);
    }

    /** The term that the current record begins, or 0. Must come before {@link #command()}. */
    public long begunTerm() {
        return CommandCodec.begunTerm(payload);
    }

    /** Where the current record ends. */
    public long offset() {
        return offset;
    }

    /** Bytes after the last complete record, known once {@link #next()} has returned false. */
    public long incompleteBytes() {
        return incompleteBytes;
    }

    @Override
    public void close() throws IOException {
        source.close();
    }

    /** Makes at least {@code bytes} available in the buffer, or returns false if the file ends first. */
    private boolean fill(int bytes) throws IOException {
        if (buffer.remaining() >= bytes) {
            return true;
        }
        if (buffer.capacity() < bytes) {
            buffer = ByteBuffer.allocate(bytes).put(buffer).flip();
        }
        long position = offset + buffer.remaining();
        buffer.compact();
        buffer.limit((int) Math.min(buffer.capacity(), buffer.position() + (limit - position)));
        while (buffer.position() < bytes && buffer.hasRemaining()) {
            int read = source.read(buffer, position);
            if (read < 0) {
                break;
            }
            position += read;
        }
        buffer.flip();
        return buffer.remaining() >= bytes;
    }

    private CorruptDataException corrupt(String problem) {
        return new CorruptDataException("Command log is damaged at byte " + offset + ": " + problem);
    }
}
