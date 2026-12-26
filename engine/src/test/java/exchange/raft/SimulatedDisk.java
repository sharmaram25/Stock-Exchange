package exchange.raft;

import exchange.log.LogRecords;
import exchange.log.LogStore;
import exchange.log.VoteStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * A disk that forgets. Whatever was not fsynced when its machine crashes is lost from some point on, and
 * the write at that point may be cut in half. Any operation can be the machine's last.
 */
final class SimulatedDisk implements LogStore, VoteStore {
    /** The machine died in the middle of what it was doing. */
    static final class Crash extends RuntimeException {
        private static final long serialVersionUID = 1;

        Crash() {
            super("crash", null, false, false);
        }
    }

    private sealed interface Change {}

    private record Appended(byte[] bytes) implements Change {}

    private record Truncated(int size) implements Change {}

    private final Random random;
    private final double crashChance;
    private final List<Change> unsynced = new ArrayList<>();
    private byte[] safe;
    private int safeSize;
    private byte[] content;
    private int size;
    private Vote vote = Vote.NONE;
    boolean calm;
    int crashesInside;
    int tornWrites;

    SimulatedDisk(Random random, double crashChance) {
        this.random = random;
        this.crashChance = crashChance;
        ByteBuffer header = LogRecords.fileHeader();
        content = new byte[1 << 12];
        size = header.remaining();
        header.get(content, 0, size);
        safe = content.clone();
        safeSize = size;
    }

    private void maybeCrash() {
        if (!calm && random.nextDouble() < crashChance) {
            crashesInside++;
            throw new Crash();
        }
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int read(ByteBuffer into, long position) {
        int length = (int) Math.min(into.remaining(), size - position);
        if (length <= 0) {
            return -1;
        }
        into.put(content, (int) position, length);
        return length;
    }

    @Override
    public void append(ByteBuffer records) {
        maybeCrash();
        byte[] bytes = new byte[records.remaining()];
        records.get(bytes);
        unsynced.add(new Appended(bytes));
        add(bytes, bytes.length);
        maybeCrash();
    }

    @Override
    public void truncate(long end) {
        maybeCrash();
        unsynced.add(new Truncated((int) end));
        size = (int) end;
        maybeCrash();
    }

    @Override
    public void sync() {
        maybeCrash();
        for (Change change : unsynced) { // cheaper than copying everything
            switch (change) {
                case Appended(byte[] bytes) -> {
                    safe = room(safe, safeSize + bytes.length);
                    System.arraycopy(bytes, 0, safe, safeSize, bytes.length);
                    safeSize += bytes.length;
                }
                case Truncated(int end) -> safeSize = end;
            }
        }
        unsynced.clear();
        maybeCrash();
    }

    private void add(byte[] bytes, int length) {
        content = room(content, size + length);
        System.arraycopy(bytes, 0, content, size, length);
        size += length;
    }

    private static byte[] room(byte[] array, int needed) {
        return needed <= array.length ? array : Arrays.copyOf(array, Math.max(needed, array.length * 2));
    }

    /** Leaves what a restarted machine finds: everything fsynced, and perhaps some of the rest. */
    void loseUnsynced() {
        List<Change> changes = List.copyOf(unsynced);
        unsynced.clear();
        content = safe.clone();
        size = safeSize;
        int survive = random.nextInt(changes.size() + 1);
        for (int i = 0; i <= survive && i < changes.size(); i++) {
            switch (changes.get(i)) {
                case Appended(byte[] bytes) -> {
                    int length = i < survive ? bytes.length : random.nextInt(bytes.length + 1);
                    if (length > 0 && length < bytes.length) {
                        tornWrites++;
                    }
                    add(bytes, length);
                }
                case Truncated(int end) -> size = i < survive ? end : size;
            }
        }
        safe = content.clone();
        safeSize = size;
    }

    byte[] safeBytes(int from, int to) {
        return to <= safeSize ? Arrays.copyOfRange(safe, from, to) : null;
    }

    byte[] bytes(int from, int to) {
        return Arrays.copyOfRange(content, from, to);
    }

    @Override
    public Vote load() {
        return vote;
    }

    @Override
    public void save(Vote next) throws IOException {
        maybeCrash();
        vote = next;
        maybeCrash();
    }
}
