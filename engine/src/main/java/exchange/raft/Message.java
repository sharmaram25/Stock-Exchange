package exchange.raft;

import exchange.engine.BinaryWriter;
import exchange.log.Position;
import exchange.log.Terms;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** What the machines of a cluster say to each other. Any message may be lost, delayed, repeated or overtaken. */
public sealed interface Message {
    int from();

    /** The sender's term, except in a trial vote. */
    long term();

    /**
     * Asks for a vote.
     *
     * @param trial only asks whether the vote would be given, which commits nobody to anything. A machine
     *              that was cut off for a while finds out this way that it is not needed, instead of
     *              forcing an election on a healthy cluster when it returns.
     */
    record AskVote(int from, long term, boolean trial, long lastTerm, long lastOffset) implements Message {}

    record GiveVote(int from, long term, boolean trial, boolean granted) implements Message {}

    /**
     * New records from the leader. Without records it is a sign of life.
     *
     * @param previous     where they go
     * @param previousTerm the term of the record before them, which proves that the logs agree up to there
     * @param committed    offset up to which the log is final
     */
    record Append(int from, long term, Position previous, long previousTerm, long committed, byte[] records)
            implements Message {}

    /** Everything up to {@code end} equals the leader's log and is on this machine's disk. */
    record Accepted(int from, long term, Position end) implements Message {}

    /** The records did not fit. The list of terms tells the leader where the two logs part. */
    record Rejected(int from, long term, Position end, List<Terms.Start> terms) implements Message {}

    /** The leader wants to stop, and asks a machine that has everything to be elected at once. */
    record TakeOver(int from, long term) implements Message {}

    static byte[] encode(Message message) {
        BinaryWriter out = new BinaryWriter();
        switch (message) {
            case AskVote m -> out.putByte(1).putInt(m.from).putLong(m.term).putByte(m.trial ? 1 : 0)
                    .putLong(m.lastTerm).putLong(m.lastOffset);
            case GiveVote m -> out.putByte(2).putInt(m.from).putLong(m.term).putByte(m.trial ? 1 : 0)
                    .putByte(m.granted ? 1 : 0);
            case Append m -> put(out.putByte(3).putInt(m.from).putLong(m.term), m.previous)
                    .putLong(m.previousTerm).putLong(m.committed).putBytes(m.records);
            case Accepted m -> put(out.putByte(4).putInt(m.from).putLong(m.term), m.end);
            case Rejected m -> {
                put(out.putByte(5).putInt(m.from).putLong(m.term), m.end).putInt(m.terms.size());
                m.terms.forEach(start -> put(out.putLong(start.term()), start.before()));
            }
            case TakeOver m -> out.putByte(6).putInt(m.from).putLong(m.term);
        }
        return out.toByteArray();
    }

    static Message decode(byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes);
        int type = in.get();
        int from = in.getInt();
        long term = in.getLong();
        return switch (type) {
            case 1 -> new AskVote(from, term, in.get() == 1, in.getLong(), in.getLong());
            case 2 -> new GiveVote(from, term, in.get() == 1, in.get() == 1);
            case 3 -> new Append(from, term, position(in), in.getLong(), in.getLong(), BinaryWriter.getBytes(in));
            case 4 -> new Accepted(from, term, position(in));
            case 5 -> {
                Position end = position(in);
                int count = in.getInt();
                List<Terms.Start> terms = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    terms.add(new Terms.Start(in.getLong(), position(in)));
                }
                yield new Rejected(from, term, end, terms);
            }
            case 6 -> new TakeOver(from, term);
            default -> throw new IllegalArgumentException("Unknown message type " + type);
        };
    }

    private static BinaryWriter put(BinaryWriter out, Position position) {
        return out.putLong(position.sequence()).putLong(position.offset());
    }

    private static Position position(ByteBuffer in) {
        return new Position(in.getLong(), in.getLong());
    }
}
