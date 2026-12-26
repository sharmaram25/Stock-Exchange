package exchange.browser.jdk;

import java.io.Serializable;

/** The parts of java.util.UUID the engine needs and TeaVM's class library lacks. */
public final class UUID implements Serializable, Comparable<UUID> {
    private final long high;
    private final long low;

    public UUID(long high, long low) {
        this.high = high;
        this.low = low;
    }

    public long getMostSignificantBits() {
        return high;
    }

    public long getLeastSignificantBits() {
        return low;
    }

    public static UUID fromString(String text) {
        String[] parts = text.split("-");
        if (parts.length != 5) {
            throw new IllegalArgumentException("Invalid UUID string: " + text);
        }
        long high = Long.parseLong(parts[0], 16) << 32 | Long.parseLong(parts[1], 16) << 16 | Long.parseLong(parts[2], 16);
        long low = Long.parseLong(parts[3], 16) << 48 | Long.parseLong(parts[4], 16);
        return new UUID(high, low);
    }

    @Override
    public String toString() {
        return hex(high >>> 32, 8) + "-" + hex(high >>> 16, 4) + "-" + hex(high, 4) + "-" + hex(low >>> 48, 4) + "-" + hex(low, 12);
    }

    private static String hex(long value, int digits) {
        StringBuilder text = new StringBuilder();
        for (int i = digits - 1; i >= 0; i--) {
            text.append(Character.forDigit((int) (value >>> 4 * i) & 15, 16));
        }
        return text.toString();
    }

    @Override
    public int hashCode() {
        long mixed = high ^ low;
        return (int) (mixed >> 32) ^ (int) mixed;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof UUID that && that.high == high && that.low == low;
    }

    @Override
    public int compareTo(UUID other) {
        int byHigh = Long.compare(high, other.high);
        return byHigh != 0 ? byHigh : Long.compare(low, other.low);
    }
}
