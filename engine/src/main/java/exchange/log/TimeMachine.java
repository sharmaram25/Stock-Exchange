package exchange.log;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.Result;
import exchange.engine.StateCodec;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Shows the exchange as it was after any command in the log. It replays, exactly as recovery does, and
 * keeps the state at intervals so that stepping backwards only replays a short stretch.
 */
public final class TimeMachine implements Closeable {
    private static final int EVERY = 4_096;
    private static final int KEEP = 64;

    public interface Log {
        LogSource open() throws IOException;
    }

    /**
     * One moment.
     *
     * @param command null at sequence 0, before the first command
     * @param engine  the state just after the command; only valid until the next call
     */
    public record Moment(
            long sequence, long timestamp, Command command, Result result, List<Event> events, Engine engine) {}

    private record Checkpoint(long offset, byte[] state) {}

    private final Log log;
    private final TreeMap<Long, Checkpoint> checkpoints = new TreeMap<>();
    private Engine engine;
    private LogReader reader;
    private Moment moment;

    /** Starts from the first command. */
    public TimeMachine(Log log) {
        this(log, new Engine(), LogFormat.FILE_HEADER);
    }

    /** Starts from a snapshot; earlier moments are then out of reach. */
    public TimeMachine(Log log, SnapshotStore.Snapshot start) {
        this(log, start.engine(), start.logOffset());
    }

    private TimeMachine(Log log, Engine start, long offset) {
        this.log = log;
        checkpoints.put(start.lastSequence(), new Checkpoint(offset, StateCodec.write(start)));
    }

    /** The earliest sequence that can be shown. */
    public long earliest() {
        return checkpoints.firstKey();
    }

    /**
     * Moves to the moment just after a command.
     *
     * @param end log offset that is known to be durable; nothing beyond it is read
     */
    public Moment at(long sequence, long end) throws IOException {
        if (sequence < earliest()) {
            throw new IllegalArgumentException("Nothing before " + earliest() + " is available");
        }
        if (moment != null && moment.sequence() == sequence) {
            return moment;
        }
        // Strictly before, because only replaying the command itself shows what it did.
        var nearest = sequence == earliest() ? checkpoints.firstEntry() : checkpoints.lowerEntry(sequence);
        if (engine == null || engine.lastSequence() >= sequence || engine.lastSequence() < nearest.getKey()) {
            restore(nearest.getValue());
        }
        reader.limit(end);
        if (engine.lastSequence() < sequence) {
            moment = null; // the engine is about to move on
        }
        while (engine.lastSequence() < sequence) {
            if (!reader.next()) {
                throw new IllegalArgumentException("Nothing after " + engine.lastSequence() + " is available");
            }
            step(reader.sequence() == sequence);
        }
        return moment;
    }

    private void restore(Checkpoint checkpoint) throws IOException {
        close();
        engine = StateCodec.read(checkpoint.state());
        reader = LogReader.over(log.open(), checkpoint.offset(), engine.lastSequence());
        moment = new Moment(engine.lastSequence(), engine.lastTimestamp(), null, null, List.of(), engine);
    }

    private void step(boolean wanted) {
        Command command = reader.command();
        List<Event> events = new ArrayList<>();
        Result result = engine.apply(reader.sequence(), reader.timestamp(), command, wanted ? events::add : event -> {});
        if (wanted) {
            moment = new Moment(reader.sequence(), reader.timestamp(), command, result, events, engine);
        }
        if (reader.sequence() % EVERY == 0 && !checkpoints.containsKey(reader.sequence())) {
            checkpoints.put(reader.sequence(), new Checkpoint(reader.offset(), StateCodec.write(engine)));
            if (checkpoints.size() > KEEP) {
                thin();
            }
        }
    }

    /** Drops every second checkpoint, so memory stays bounded and coverage stays even. */
    private void thin() {
        boolean drop = false;
        for (long sequence : List.copyOf(checkpoints.keySet())) {
            if (drop) {
                checkpoints.remove(sequence);
            }
            drop = !drop;
        }
    }

    @Override
    public void close() throws IOException {
        if (reader != null) {
            reader.close();
        }
        reader = null;
        engine = null;
        moment = null;
    }
}
