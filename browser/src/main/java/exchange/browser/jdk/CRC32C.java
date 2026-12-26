package exchange.browser.jdk;

import java.nio.ByteBuffer;

/** java.util.zip.CRC32C, which TeaVM's class library lacks: the Castagnoli polynomial, one byte at a time. */
public final class CRC32C {
    private static final int[] TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int crc = i;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? crc >>> 1 ^ 0x82F63B78 : crc >>> 1;
            }
            TABLE[i] = crc;
        }
    }

    private int crc = -1;

    public void update(byte[] bytes) {
        for (byte b : bytes) {
            crc = crc >>> 8 ^ TABLE[(crc ^ b) & 0xFF];
        }
    }

    public void update(ByteBuffer bytes) {
        while (bytes.hasRemaining()) {
            crc = crc >>> 8 ^ TABLE[(crc ^ bytes.get()) & 0xFF];
        }
    }

    public long getValue() {
        return ~crc & 0xFFFFFFFFL;
    }

    public void reset() {
        crc = -1;
    }
}
