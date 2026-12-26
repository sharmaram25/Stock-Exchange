package exchange.engine;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** A growable big-endian buffer. */
public final class BinaryWriter {
    private ByteBuffer buffer = ByteBuffer.allocate(256);

    public BinaryWriter putByte(int value) {
        room(1).put((byte) value);
        return this;
    }

    public BinaryWriter putInt(int value) {
        room(4).putInt(value);
        return this;
    }

    public BinaryWriter putLong(long value) {
        room(8).putLong(value);
        return this;
    }

    public BinaryWriter putUuid(UUID value) {
        return putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
    }

    public BinaryWriter putString(String value) {
        return putBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    /** Length-prefixed. */
    public BinaryWriter putBytes(byte[] value) {
        putInt(value.length);
        room(value.length).put(value);
        return this;
    }

    public int size() {
        return buffer.position();
    }

    /** Overwrites an int written earlier. */
    public void setInt(int position, int value) {
        buffer.putInt(position, value);
    }

    /** The bytes written so far. The view is only valid until the next write. */
    public ByteBuffer view(int from, int to) {
        return slice(buffer, from, to - from);
    }

    /** Same as {@code buffer.slice(start, length)}, in the older methods that also exist in browsers. */
    public static ByteBuffer slice(ByteBuffer buffer, int start, int length) {
        return buffer.duplicate().clear().position(start).limit(start + length).slice();
    }

    public void clear() {
        buffer.clear();
    }

    public byte[] toByteArray() {
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    public static UUID getUuid(ByteBuffer in) {
        return new UUID(in.getLong(), in.getLong());
    }

    public static String getString(ByteBuffer in) {
        return new String(getBytes(in), StandardCharsets.UTF_8);
    }

    public static byte[] getBytes(ByteBuffer in) {
        byte[] bytes = new byte[in.getInt()];
        in.get(bytes);
        return bytes;
    }

    private ByteBuffer room(int bytes) {
        if (buffer.remaining() < bytes) {
            int size = Math.max(buffer.capacity() * 2, buffer.position() + bytes);
            buffer = ByteBuffer.allocate(size).put(buffer.flip());
        }
        return buffer;
    }
}
