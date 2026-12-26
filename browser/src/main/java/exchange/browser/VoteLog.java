package exchange.browser;

import exchange.log.LogStore;
import exchange.log.VoteStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Votes, one after the other, of which the last one counts. Browser storage cannot replace a file in one
 * step, but it can append to one.
 */
final class VoteLog implements VoteStore {
    private static final int RECORD = 16;

    private final LogStore file;

    VoteLog(LogStore file) {
        this.file = file;
    }

    @Override
    public Vote load() throws IOException {
        Vote last = Vote.NONE;
        long whole = 0;
        for (; whole + RECORD <= file.size(); whole += RECORD) {
            ByteBuffer record = ByteBuffer.allocate(RECORD);
            while (record.hasRemaining() && file.read(record, whole + record.position()) >= 0) {
                // Until it is complete.
            }
            record.flip();
            if (record.getInt(12) != crc(record)) {
                break; // was being written when the machine died, so nobody was told of it
            }
            last = new Vote(record.getLong(0), record.getInt(8));
        }
        if (whole < file.size()) {
            file.truncate(whole);
            file.sync();
        }
        return last;
    }

    @Override
    public void save(Vote vote) throws IOException {
        ByteBuffer record = ByteBuffer.allocate(RECORD).putLong(vote.term()).putInt(vote.candidate());
        record.putInt(crc(record)).flip();
        file.append(record);
        file.sync();
    }

    private static int crc(ByteBuffer record) {
        CRC32C crc = new CRC32C();
        crc.update(ByteBuffer.wrap(record.array(), 0, RECORD - 4));
        return (int) crc.getValue();
    }
}
