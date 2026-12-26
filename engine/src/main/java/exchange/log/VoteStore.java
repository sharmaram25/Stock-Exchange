package exchange.log;

import java.io.IOException;

/** Keeps this machine's vote. */
public interface VoteStore {
    /** @param candidate whom this machine voted for in the term, or 0 */
    record Vote(long term, int candidate) {
        public static final Vote NONE = new Vote(0, 0);
    }

    Vote load() throws IOException;

    /** Returns once the vote is durable. */
    void save(Vote vote) throws IOException;
}
