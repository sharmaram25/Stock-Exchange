package exchange.raft;

import exchange.core.EventSink;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.Result;
import exchange.log.LogReader;
import exchange.log.LogStore;
import exchange.log.Position;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * One machine's copy of the exchange: a log that is kept equal to the others', and an engine that applies
 * whatever in it is final. The leader, the followers and a restart all apply commands by reading them back
 * from the log, so there is only one path to get right.
 *
 * <p>Like {@link Raft} it has no thread or clock of its own. The server, the browser edition and the
 * simulated clusters in the tests all run this class.
 */
public final class Replica {
    /** Hears about one command, exactly once. */
    public interface Answer {
        /** The command is final, and this is its result. */
        void result(Result result);

        /**
         * This machine lost the leadership first. The command may or may not take effect, and sending it
         * again with the same key is the way to find out.
         */
        void unknown();
    }

    /** So that a long log does not keep a leader from sending heartbeats, or a follower from hearing them. */
    private static final int MOST_AT_ONCE = 4_096;

    private record Waiting(long sequence, Answer answer) {}

    private final Raft raft;
    private final Engine engine;
    private final LogReader reader;
    private final EventSink sink;
    private final Deque<Waiting> waiting = new ArrayDeque<>();

    /** @param applied the position in the log that the engine's state belongs to */
    public Replica(Raft raft, Engine engine, LogStore log, Position applied, EventSink sink) throws IOException {
        this.raft = raft;
        this.engine = engine;
        this.reader = LogReader.over(log, applied.offset(), applied.sequence());
        this.sink = sink;
    }

    public Raft raft() {
        return raft;
    }

    public Engine engine() {
        return engine;
    }

    /**
     * Whether this machine leads and has caught up: a new leader first has to apply what the one before it
     * left behind.
     */
    public boolean leads() {
        return raft.role() == Raft.Role.LEADER && raft.isFromThisTerm(reader.offset());
    }

    /** Everything up to here is final and part of the engine's state. */
    public Position applied() {
        return new Position(reader.sequence(), reader.offset());
    }

    /** Whether there are final commands that still have to be applied. */
    public boolean isBehind() {
        return reader.offset() < raft.committed();
    }

    /** Commands that were logged here and are not final yet. */
    public int waiting() {
        return waiting.size();
    }

    /** Only on the leader. The answer comes from a later {@link #flush}. */
    public void propose(long time, Command command, Answer answer) {
        waiting.add(new Waiting(raft.propose(time, command), answer));
    }

    public void receive(Message message, long now) throws IOException {
        long before = raft.leading();
        raft.receive(message, now);
        giveUpUnlessLeading(before);
    }

    public void tick(long now) throws IOException {
        long before = raft.leading();
        raft.tick(now);
        giveUpUnlessLeading(before);
    }

    /** At once, because another leader's commands may now take these sequence numbers. */
    private void giveUpUnlessLeading(long term) {
        if (term >= 0 && raft.leading() != term) {
            giveUp();
        }
    }

    /** Tells everyone still waiting that they will not learn the outcome from this machine. */
    public void giveUp() {
        List<Waiting> lost = List.copyOf(waiting);
        waiting.clear();
        lost.forEach(entry -> entry.answer().unknown());
    }

    /**
     * Writes, sends and fsyncs what is new, then applies and answers what became final. If that is a lot,
     * some of it is left for the next call, and {@link #isBehind} says so.
     */
    public void flush(long now) throws IOException {
        raft.flush(now);
        reader.limit(raft.committed());
        for (int i = 0; i < MOST_AT_ONCE && reader.next(); i++) {
            List<Event> events = new ArrayList<>();
            Result result = engine.apply(reader.sequence(), reader.timestamp(), reader.command(), events::add);
            sink.accept(reader.sequence(), reader.timestamp(), events);
            if (!waiting.isEmpty() && waiting.getFirst().sequence() == reader.sequence()) {
                waiting.removeFirst().answer().result(result);
            }
        }
    }
}
