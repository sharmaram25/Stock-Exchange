package exchange.core;

import exchange.raft.Raft;
import exchange.raft.Replica;
import java.util.List;

/**
 * The cluster as one machine sees it.
 *
 * @param leads    whether this machine leads and accepts commands
 * @param leader   0 while there is none
 * @param logBytes the size of this machine's log
 * @param sequence the last command that this machine has applied
 * @param others   known to the leader only
 */
public record ClusterStatus(
        int self, Raft.Role role, boolean leads, long term, int leader, long logBytes, long sequence,
        List<Other> others) {
    /** @param behind bytes of the log that are not on that machine's disk yet, or -1 if nothing was heard */
    public record Other(int id, boolean reachable, long behind) {}

    public static ClusterStatus of(int self, Replica replica, long now) {
        Raft raft = replica.raft();
        long end = raft.written().offset();
        List<Other> others = raft.peers(now).stream()
                .map(peer -> new Other(peer.id(), peer.reachable(), peer.stored() == 0 ? -1 : end - peer.stored()))
                .toList();
        return new ClusterStatus(self, raft.role(), replica.leads(), raft.term(), raft.leader(), end,
                replica.applied().sequence(), others);
    }

    /** Whether losing this machine now would leave enough others to carry on. */
    public boolean canSpareThisMachine() {
        return leads && others.stream().filter(Other::reachable).count() * 2 > others.size();
    }
}
