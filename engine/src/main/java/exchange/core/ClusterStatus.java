package exchange.core;

import exchange.raft.Raft;
import java.util.List;

/**
 * The cluster as one machine sees it.
 *
 * @param leads    whether this machine leads and accepts commands
 * @param leader   0 while there is none
 * @param logBytes the size of this machine's log
 * @param others   known to the leader only
 */
public record ClusterStatus(int self, Raft.Role role, boolean leads, long term, int leader, long logBytes, List<Other> others) {
    /** @param behind bytes of the log that are not on that machine's disk yet, or -1 if nothing was heard */
    public record Other(int id, boolean reachable, long behind) {}

    /** Whether losing this machine now would leave enough others to carry on. */
    public boolean canSpareThisMachine() {
        return leads && others.stream().filter(Other::reachable).count() * 2 > others.size();
    }
}
