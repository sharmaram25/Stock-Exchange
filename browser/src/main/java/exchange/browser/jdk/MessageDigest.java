package exchange.browser.jdk;

import java.security.NoSuchAlgorithmException;

/** SHA-256 from FIPS 180-4, behind the two methods of java.security.MessageDigest that the engine calls. */
public final class MessageDigest {
    private static final int[] K = new int[64];
    private static final int[] INITIAL = new int[8];

    static {
        // The constants are the first 32 fractional bits of the roots of the first 64 primes.
        int found = 0;
        for (int candidate = 2; found < 64; candidate++) {
            if (isPrime(candidate)) {
                if (found < 8) {
                    INITIAL[found] = fraction(candidate, 2);
                }
                K[found++] = fraction(candidate, 3);
            }
        }
    }

    private MessageDigest() {}

    public static MessageDigest getInstance(String algorithm) throws NoSuchAlgorithmException {
        if (!algorithm.equals("SHA-256")) {
            throw new NoSuchAlgorithmException(algorithm);
        }
        return new MessageDigest();
    }

    public byte[] digest(byte[] message) {
        int[] state = INITIAL.clone();
        int[] words = new int[64];
        int whole = message.length / 64 * 64;
        for (int at = 0; at < whole; at += 64) {
            block(message, at, state, words);
        }

        int rest = message.length - whole;
        byte[] tail = new byte[rest < 56 ? 64 : 128];
        System.arraycopy(message, whole, tail, 0, rest);
        tail[rest] = (byte) 0x80;
        long bits = message.length * 8L;
        for (int i = 0; i < 8; i++) {
            tail[tail.length - 1 - i] = (byte) (bits >>> 8 * i);
        }
        for (int at = 0; at < tail.length; at += 64) {
            block(tail, at, state, words);
        }

        byte[] result = new byte[32];
        for (int i = 0; i < 32; i++) {
            result[i] = (byte) (state[i / 4] >>> 24 - i % 4 * 8);
        }
        return result;
    }

    private static void block(byte[] bytes, int at, int[] state, int[] w) {
        for (int i = 0; i < 16; i++, at += 4) {
            w[i] = bytes[at] << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8 | bytes[at + 3] & 0xFF;
        }
        for (int i = 16; i < 64; i++) {
            int s0 = rotate(w[i - 15], 7) ^ rotate(w[i - 15], 18) ^ w[i - 15] >>> 3;
            int s1 = rotate(w[i - 2], 17) ^ rotate(w[i - 2], 19) ^ w[i - 2] >>> 10;
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        int a = state[0], b = state[1], c = state[2], d = state[3];
        int e = state[4], f = state[5], g = state[6], h = state[7];
        for (int i = 0; i < 64; i++) {
            int t1 = h + (rotate(e, 6) ^ rotate(e, 11) ^ rotate(e, 25)) + (e & f ^ ~e & g) + K[i] + w[i];
            int t2 = (rotate(a, 2) ^ rotate(a, 13) ^ rotate(a, 22)) + (a & b ^ a & c ^ b & c);
            h = g;
            g = f;
            f = e;
            e = d + t1;
            d = c;
            c = b;
            b = a;
            a = t1 + t2;
        }
        state[0] += a;
        state[1] += b;
        state[2] += c;
        state[3] += d;
        state[4] += e;
        state[5] += f;
        state[6] += g;
        state[7] += h;
    }

    private static int rotate(int value, int by) {
        return value >>> by | value << 32 - by;
    }

    private static boolean isPrime(int candidate) {
        for (int divisor = 2; divisor * divisor <= candidate; divisor++) {
            if (candidate % divisor == 0) {
                return false;
            }
        }
        return true;
    }

    /** The first 32 bits after the point of the square or cube root, in whole numbers only. */
    private static int fraction(int value, int root) {
        java.math.BigInteger target = java.math.BigInteger.valueOf(value).shiftLeft(32 * root);
        java.math.BigInteger low = java.math.BigInteger.ZERO;
        for (int bit = 36; bit >= 0; bit--) {
            java.math.BigInteger next = low.setBit(bit);
            if (next.pow(root).compareTo(target) <= 0) {
                low = next;
            }
        }
        return low.intValue();
    }
}
