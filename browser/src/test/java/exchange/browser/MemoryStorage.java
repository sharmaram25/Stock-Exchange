package exchange.browser;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** A log in memory that knows which part of it was flushed. */
final class MemoryStorage implements LocalExchange.Storage {
    private byte[] bytes = new byte[1 << 16];
    private int size;
    int flushed;

    MemoryStorage() {}

    /** What is left of another log after its owner was killed. */
    MemoryStorage(MemoryStorage other, int survived) {
        bytes = Arrays.copyOf(other.bytes, Math.max(1, survived));
        size = survived;
    }

    byte[] toByteArray() {
        return Arrays.copyOf(bytes, size);
    }

    @Override
    public int read(ByteBuffer into, long position) {
        if (position >= size) {
            return -1;
        }
        int count = (int) Math.min(into.remaining(), size - position);
        into.put(bytes, (int) position, count);
        return count;
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public void append(ByteBuffer more) {
        int count = more.remaining();
        if (size + count > bytes.length) {
            bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, size + count));
        }
        more.get(bytes, size, count);
        size += count;
    }

    @Override
    public void truncate(long length) {
        size = (int) length;
    }

    @Override
    public void flush() {
        flushed = size;
    }
}
