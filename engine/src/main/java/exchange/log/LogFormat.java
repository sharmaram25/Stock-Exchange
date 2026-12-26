package exchange.log;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Layout of the command log. All numbers are big-endian.
 *
 * <pre>
 * file   = magic (4) | version (4) | record*
 * record = length (4) | sequence (8) | header CRC (4) | payload (length) | record CRC (4)
 * </pre>
 *
 * The header CRC covers length and sequence; the record CRC covers everything before it. Without the
 * header CRC, a damaged length in the middle of the file could make a record seem to run past the end,
 * which would look like an unfinished last write and get every later record truncated.
 */
final class LogFormat {
    static final int MAGIC = 0x52504C58; // "RPLX"
    static final int VERSION = 2;
    static final int FILE_HEADER = 8;

    static final int HEADER = 16;
    static final int TRAILER = 4;
    static final int MAX_PAYLOAD = 1 << 20;

    private LogFormat() {}

    static int crc(ByteBuffer bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }
}
