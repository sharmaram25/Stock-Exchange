package exchange.log;

import java.util.ArrayList;
import java.util.List;

/**
 * Which part of a log was written under which leader. A term begins with a record that says so, and lasts
 * until the next such record. A log that never belonged to a cluster is all in term 0.
 *
 * <p>Two logs that both contain a term agree on everything up to its beginning, because only one leader
 * ever wrote in that term. Finding where two logs part is therefore a matter of comparing these lists.
 */
public final class Terms {
    /** @param before the position just before the record that begins the term */
    public record Start(long term, Position before) {}

    private final List<Start> starts = new ArrayList<>();

    public void begin(long term, Position before) throws CorruptDataException {
        if (term <= last()) {
            throw new CorruptDataException("Term " + term + " begins after term " + last());
        }
        starts.add(new Start(term, before));
    }

    /** The term of the newest record. */
    public long last() {
        return starts.isEmpty() ? 0 : starts.getLast().term();
    }

    /** The term of the record that ends at this offset. */
    public long at(long offset) {
        int low = 0;
        int high = starts.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (starts.get(middle).before().offset() < offset) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low == 0 ? 0 : starts.get(low - 1).term();
    }

    /** Forgets the terms that began at or after this offset. */
    public void truncate(long offset) {
        while (!starts.isEmpty() && starts.getLast().before().offset() >= offset) {
            starts.removeLast();
        }
    }

    public List<Start> starts() {
        return List.copyOf(starts);
    }

    /** The last position up to which this log, ending at {@code end}, is the same as another one. */
    public Position common(Position end, List<Start> others, Position otherEnd) {
        for (int mine = starts.size() - 1, theirs = others.size() - 1; mine >= 0 && theirs >= 0; ) {
            long difference = starts.get(mine).term() - others.get(theirs).term();
            if (difference == 0) {
                return earlier(endOf(starts, mine, end), endOf(others, theirs, otherEnd));
            } else if (difference > 0) {
                mine--;
            } else {
                theirs--;
            }
        }
        return Position.START;
    }

    private static Position endOf(List<Start> starts, int index, Position end) {
        return index + 1 < starts.size() ? starts.get(index + 1).before() : end;
    }

    private static Position earlier(Position a, Position b) {
        return a.offset() <= b.offset() ? a : b;
    }
}
