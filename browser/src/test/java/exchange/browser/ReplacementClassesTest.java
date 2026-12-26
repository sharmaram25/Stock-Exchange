package exchange.browser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The stand-ins for missing JDK classes must behave exactly like the originals. */
class ReplacementClassesTest {
    private final Random random = new Random(3);

    @Test
    void checksumsAndDigestsMatchTheJdk() throws Exception {
        for (int length = 0; length < 300; length++) {
            byte[] bytes = new byte[length];
            random.nextBytes(bytes);
            var crc = new java.util.zip.CRC32C();
            var ours = new exchange.browser.jdk.CRC32C();
            crc.update(ByteBuffer.wrap(bytes));
            ours.update(ByteBuffer.wrap(bytes));
            assertEquals(crc.getValue(), ours.getValue());

            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            assertArrayEquals(digest, exchange.browser.jdk.MessageDigest.getInstance("SHA-256").digest(bytes));
            assertEquals(java.util.HexFormat.of().formatHex(digest),
                    exchange.browser.jdk.HexFormat.of().formatHex(digest));
        }
    }

    @Test
    void uuidsMatchTheJdk() {
        for (int i = 0; i < 1_000; i++) {
            var jdk = new java.util.UUID(random.nextLong(), random.nextLong());
            var ours = exchange.browser.jdk.UUID.fromString(jdk.toString());
            assertEquals(jdk.toString(), ours.toString());
            assertEquals(jdk.hashCode(), ours.hashCode());
            assertEquals(jdk.getMostSignificantBits(), ours.getMostSignificantBits());
            assertEquals(jdk.getLeastSignificantBits(), ours.getLeastSignificantBits());
        }
    }
}
