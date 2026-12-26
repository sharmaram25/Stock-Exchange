package exchange.log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Remembers the current term and whom this machine voted for in it. Forgetting either could let it vote
 * twice, and so elect two leaders. Replaced as a whole, so it is never half written.
 */
public final class VoteFile implements VoteStore {
    private static final int BYTES = 16;

    private final Path file;

    VoteFile(Path file) {
        this.file = file;
    }

    @Override
    public Vote load() throws IOException {
        if (!Files.exists(file)) {
            return Vote.NONE;
        }
        ByteBuffer in = ByteBuffer.wrap(Files.readAllBytes(file));
        if (in.remaining() != BYTES || LogFormat.crc(in.duplicate().limit(12)) != in.getInt(12)) {
            throw new CorruptDataException("The vote file " + file + " is damaged");
        }
        return new Vote(in.getLong(), in.getInt());
    }

    @Override
    public void save(Vote vote) throws IOException {
        ByteBuffer out = ByteBuffer.allocate(BYTES).putLong(vote.term()).putInt(vote.candidate());
        out.putInt(LogFormat.crc(out.duplicate().flip())).flip();
        Path temporary = file.resolveSibling("vote.tmp");
        try (FileChannel channel = FileChannel.open(
                temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            while (out.hasRemaining()) {
                channel.write(out);
            }
            channel.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        Directories.sync(file.toAbsolutePath().getParent());
    }
}
