package exchange.replica;

import exchange.log.LogSource;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/** CRC32C over the beginning of a log, to tell whether two logs share a history. */
final class Checksum {
    private Checksum() {}

    static int of(LogSource log, long end) throws IOException {
        CRC32C crc = new CRC32C();
        ByteBuffer buffer = ByteBuffer.allocate(Replicator.CHUNK);
        for (long offset = 0; offset < end; ) {
            buffer.clear().limit((int) Math.min(buffer.capacity(), end - offset));
            int read = log.read(buffer, offset);
            if (read < 0) {
                throw new IOException("The log is shorter than " + end + " bytes");
            }
            offset += read;
            crc.update(buffer.flip());
        }
        return (int) crc.getValue();
    }
}
