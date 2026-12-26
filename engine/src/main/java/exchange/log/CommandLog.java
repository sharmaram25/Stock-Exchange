package exchange.log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** The log as a file. */
public final class CommandLog implements LogStore {
    private final FileChannel channel;
    private long size;

    private CommandLog(FileChannel channel, long size) {
        this.channel = channel;
        this.size = size;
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
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        CommandLog log = new CommandLog(channel, channel.size());
        if (log.size > end) {
            log.truncate(end);
            channel.force(true);
        }
        return log;
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int read(ByteBuffer into, long position) throws IOException {
        return channel.read(into, position);
    }

    @Override
    public void append(ByteBuffer records) throws IOException {
        while (records.hasRemaining()) {
            size += channel.write(records, size);
        }
    }

    @Override
    public void truncate(long end) throws IOException {
        channel.truncate(end);
        size = end;
    }

    @Override
    public void sync() throws IOException {
        channel.force(false);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
