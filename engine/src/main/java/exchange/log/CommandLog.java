package exchange.log;

import exchange.engine.Command;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** The writing end of the log. Records are only durable once {@link #sync()} has returned. */
public final class CommandLog implements Closeable {
    private final FileChannel channel;
    private final LogRecords pending = new LogRecords();
    private long durableOffset;

    private CommandLog(FileChannel channel, long durableOffset) {
        this.channel = channel;
        this.durableOffset = durableOffset;
    }

    /** Creates an empty log if there is none, or if a crash cut the creation short. */
    static void createIfMissing(Path file) throws IOException {
        if (Files.exists(file) && Files.size(file) >= LogFormat.FILE_HEADER) {
            return;
        }
        try (FileChannel channel =
                FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            ByteBuffer header = LogRecords.fileHeader();
            while (header.hasRemaining()) {
                channel.write(header, header.position());
            }
            channel.force(true);
        }
        Directories.sync(file.getParent());
    }

    /** Opens the log for appending after {@code end}, discarding anything beyond it. */
    static CommandLog openAt(Path file, long end) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE);
        if (channel.size() > end) {
            channel.truncate(end);
            channel.force(true);
        }
        channel.position(end);
        return new CommandLog(channel, end);
    }

    public void append(long sequence, long timestamp, Command command) {
        pending.append(sequence, timestamp, command);
    }

    /**
     * Writes and fsyncs everything appended so far. If this throws, the log must not be used again: after
     * a failed fsync the operating system may already have dropped the data, so a retry proves nothing.
     */
    public void sync() throws IOException {
        ByteBuffer bytes = pending.bytes();
        while (bytes.hasRemaining()) {
            channel.write(bytes);
        }
        channel.force(false);
        durableOffset += pending.size();
        pending.clear();
    }

    /** Writes and fsyncs records copied from another log. The same warning applies. */
    public void copy(ByteBuffer records) throws IOException {
        int size = records.remaining();
        while (records.hasRemaining()) {
            channel.write(records);
        }
        channel.force(false);
        durableOffset += size;
    }

    public long durableOffset() {
        return durableOffset;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
