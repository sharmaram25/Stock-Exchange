package exchange.raft;

import exchange.engine.Command;
import exchange.log.LogBlock;
import exchange.log.LogReader;
import exchange.log.LogRecords;
import exchange.log.LogStore;
import exchange.log.Position;
import exchange.log.Terms;
import exchange.log.VoteStore;
import exchange.log.VoteStore.Vote;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Keeps the logs of several machines the same, following the Raft consensus algorithm (Ongaro and
 * Ousterhout, 2014). One machine leads: it alone adds records, and a record is final once a majority has it
 * on disk. If the leader falls silent, the others elect a new one, which is certain to have every final
 * record. With no other machines this is simply a log.
 *
 * <p>There is no thread, clock or socket in here. Whoever runs it passes in the time and the messages, and
 * must call {@link #flush} after each round of them. That lets a test run whole clusters in simulated time,
 * with every kind of failure, and repeat any run exactly.
 *
 * <p>Two things differ from the paper. Positions are byte offsets, because equal logs are equal byte for
 * byte. And the log is never compacted, so there are no snapshots to send: a machine that was away for long
 * simply reads on where it stopped.
 */
public final class Raft {
    /** Sends messages without waiting. It may lose, repeat or reorder them. */
    public interface Network {
        void send(int to, Message message);
    }

    public enum Role { FOLLOWER, CANDIDATE, LEADER }

    /**
     * @param self           this machine's number, from 1
     * @param others         the numbers of the other machines
     * @param electionMillis how long a leader may be silent; a machine waits this long, and up to twice as
     *                       long at random, so that usually only one becomes a candidate
     * @param blockBytes     how much of the log goes into one message at most, unless one record is larger
     */
    public record Settings(
            int self, List<Integer> others, int electionMillis, int heartbeatMillis, int blockBytes) {
        public static final Settings ALONE = new Settings(1, List.of(), 1_000, 100, 1 << 18);

        public Settings {
            others = List.copyOf(others);
        }

        int majority() {
            return (others.size() + 1) / 2 + 1;
        }
    }

    /** What the leader knows about another machine. */
    private static final class Peer {
        final int id;
        /** Where the next records go. A guess until the first answer. */
        Position next;
        /** Everything up to here is known to be on its disk. */
        long stored;
        /** Where sending began again after a misunderstanding. */
        long resumedAt;
        boolean probing = true;
        long heardAt;
        long sentAt;

        Peer(int id, Position next, long now) {
            this.id = id;
            this.next = next;
            this.resumedAt = next.offset();
            this.heardAt = now;
            this.sentAt = Long.MIN_VALUE / 2;
        }
    }

    /** How many full blocks may be on their way to one machine without an answer. */
    private static final long WINDOW = 16;

    private final Settings settings;
    private final LogStore log;
    private final Terms terms;
    private final VoteStore votes;
    private final Network network;
    private final Random random;
    private final LogRecords proposed = new LogRecords();

    private Role role = Role.FOLLOWER;
    private long term;
    private int votedFor;
    private int leader;
    /** The end of the log, some of which may not be fsynced yet. */
    private Position written;
    private boolean unsynced;
    /** The end of the part that is on this machine's disk. */
    private long synced;
    private long committed;
    private long latestTime;
    private long lastProposed;

    private long electionAt;
    private long heardAt;

    // As a candidate.
    private boolean trial;
    private final Set<Integer> supporters = new HashSet<>();

    // As a leader.
    private final List<Peer> peers = new ArrayList<>();

    // As a follower: how far the log is known to equal the leader's.
    private Position verified = Position.START;
    private boolean answerDue;

    /**
     * @param end        where the log ends; every record before it was checked
     * @param committed  how much of the log is known to be final: whatever a snapshot contains
     * @param latestTime the highest timestamp in the log
     */
    public Raft(Settings settings, LogStore log, Position end, Terms terms, long committed, long latestTime,
            VoteStore votes, Network network, Random random, long now) throws IOException {
        this.settings = settings;
        this.log = log;
        this.written = end;
        this.synced = end.offset();
        this.lastProposed = end.sequence();
        this.terms = terms;
        this.committed = committed;
        this.latestTime = latestTime;
        this.votes = votes;
        this.network = network;
        this.random = random;
        if (settings.others().isEmpty()) {
            role = Role.LEADER;
            leader = settings.self();
            term = terms.last();
            this.committed = end.offset();
            return;
        }
        Vote vote = votes.load();
        if (vote.term() < terms.last()) {
            throw new IOException("The log is from term " + terms.last() + " but the last vote is from term "
                    + vote.term() + ". Was the vote file lost? This machine might vote twice.");
        }
        if (end.sequence() > 0 && terms.at(Position.START.offset() + 1) == 0) {
            throw new IOException("This log is from an exchange that ran alone, so the others cannot have it.");
        }
        term = vote.term();
        votedFor = vote.candidate();
        heardAt = now;
        restartElectionTimer(now);
    }

    // ---------------------------------------------------------------- what the owner sees

    public Role role() {
        return role;
    }

    public long term() {
        return term;
    }

    /** The leader as far as this machine knows, or 0. */
    public int leader() {
        return leader;
    }

    /** Everything up to this offset is final. */
    public long committed() {
        return committed;
    }

    public Position written() {
        return written;
    }

    /** The term in which this machine is the leader, or -1 when it is not. */
    long leading() {
        return role == Role.LEADER ? term : -1;
    }

    /** Whether the record that ends here was written in the current term. Always true without a cluster. */
    boolean isFromThisTerm(long offset) {
        return terms.at(offset) == term;
    }

    /** @param stored how much of the log is on that machine's disk, as far as the leader knows */
    public record PeerState(int id, long stored, boolean reachable) {}

    /** Empty unless this machine is the leader. */
    public List<PeerState> peers(long now) {
        return peers.stream().map(peer -> new PeerState(peer.id, peer.stored, isReachable(peer, now))).toList();
    }

    private boolean isReachable(Peer peer, long now) {
        return peer.stored > 0 && now - peer.heardAt < settings.electionMillis();
    }

    // ---------------------------------------------------------------- the leader adds records

    /**
     * Adds a command to the log. It is written, sent and fsynced by the next {@link #flush}, and final once
     * {@link #committed} has passed it.
     *
     * @return its sequence number
     */
    public long propose(long time, Command command) {
        if (role != Role.LEADER) {
            throw new IllegalStateException("Only the leader adds to the log");
        }
        latestTime = Math.max(latestTime, time); // the clock may step back, or be behind the last leader's
        proposed.append(++lastProposed, latestTime, command);
        return lastProposed;
    }

    /** Must follow every round of messages and proposals. */
    public void flush(long now) throws IOException {
        if (role == Role.LEADER && proposed.size() > 0) {
            byte[] records = settings.others().isEmpty() ? LogBlock.EMPTY : copy(proposed.bytes());
            Position before = written;
            write(proposed.bytes(), lastProposed);
            proposed.clear();
            // Sent before the fsync here, so that all disks work at the same time.
            for (Peer peer : peers) {
                if (!peer.probing && peer.next.equals(before) && records.length <= settings.blockBytes() && hasRoom(peer)) {
                    send(peer, records, written, now);
                } else {
                    stream(peer, now);
                }
            }
        }
        if (unsynced) {
            log.sync();
            unsynced = false;
            synced = written.offset();
        }
        if (role == Role.LEADER) {
            advance();
        } else if (answerDue) {
            answerDue = false;
            network.send(leader, new Message.Accepted(settings.self(), term, verified));
        }
    }

    private void write(ByteBuffer records, long lastSequence) throws IOException {
        long end = written.offset() + records.remaining();
        log.append(records);
        written = new Position(lastSequence, end);
        unsynced = true;
    }

    /** A record is final once a majority has it, but only if it, or one after it, is from this term. */
    private void advance() {
        long[] stored = new long[peers.size() + 1];
        stored[0] = synced;
        for (int i = 0; i < peers.size(); i++) {
            stored[i + 1] = peers.get(i).stored;
        }
        Arrays.sort(stored);
        long majority = stored[stored.length - settings.majority()];
        // A majority having an older leader's record does not make it final: a machine without it could
        // still win an election and overwrite it. Once a record of this term is there, none can.
        if (majority > committed && (peers.isEmpty() || terms.at(majority) == term)) {
            committed = majority;
        }
    }

    private boolean hasRoom(Peer peer) {
        return peer.next.offset() - Math.max(peer.stored, peer.resumedAt) < WINDOW * settings.blockBytes();
    }

    /** Sends the machine everything it does not have, as far as the window allows. */
    private void stream(Peer peer, long now) throws IOException {
        while (!peer.probing && peer.next.offset() < written.offset() && hasRoom(peer)) {
            byte[] records = LogBlock.read(log, peer.next.offset(), written.offset(), settings.blockBytes());
            long end = peer.next.offset() + records.length;
            long last = LogBlock.sequence(records, LogBlock.boundary(records, records.length - 1));
            send(peer, records, new Position(last, end), now);
        }
    }

    private void send(Peer peer, byte[] records, Position end, long now) {
        network.send(peer.id, new Message.Append(settings.self(), term, peer.next, terms.at(peer.next.offset()),
                committed, records));
        peer.next = end;
        peer.sentAt = now;
    }

    // ---------------------------------------------------------------- time

    public void tick(long now) throws IOException {
        if (settings.others().isEmpty()) {
            return;
        }
        if (role == Role.LEADER) {
            long reachable = peers.stream().filter(peer -> now - peer.heardAt < 2L * settings.electionMillis()).count();
            if (reachable + 1 < settings.majority()) {
                follow(term, 0, now); // the others may have elected someone else by now
                return;
            }
            for (Peer peer : peers) {
                if (now - peer.heardAt > 4L * settings.heartbeatMillis()) {
                    peer.probing = true;
                }
                if (now - peer.sentAt >= settings.heartbeatMillis()) {
                    send(peer, LogBlock.EMPTY, peer.next, now);
                }
            }
        } else if (now >= electionAt) {
            role = Role.CANDIDATE;
            leader = 0;
            trial = true;
            campaign(term + 1, now);
        }
    }

    /** When {@link #tick} has something to do at the latest. */
    public long nextTick(long now) {
        return role == Role.LEADER ? now + settings.heartbeatMillis() / 2 : electionAt;
    }

    private void restartElectionTimer(long now) {
        electionAt = now + settings.electionMillis() + random.nextInt(settings.electionMillis());
    }

    // ---------------------------------------------------------------- elections

    private void campaign(long forTerm, long now) {
        restartElectionTimer(now);
        supporters.clear();
        supporters.add(settings.self());
        for (int other : settings.others()) {
            network.send(other,
                    new Message.AskVote(settings.self(), forTerm, trial, terms.last(), written.offset()));
        }
    }

    private void asked(Message.AskVote request, long now) throws IOException {
        boolean complete = request.lastTerm() > terms.last()
                || request.lastTerm() == terms.last() && request.lastOffset() >= written.offset();
        if (request.trial()) {
            boolean led = role == Role.LEADER || leader != 0 && now - heardAt < settings.electionMillis();
            boolean granted = !led && complete && request.term() > term;
            network.send(request.from(), new Message.GiveVote(
                    settings.self(), granted ? request.term() : term, true, granted));
            return;
        }
        boolean granted = request.term() == term && complete
                && (votedFor == 0 || votedFor == request.from());
        if (granted) {
            if (votedFor == 0) {
                votedFor = request.from();
                votes.save(new Vote(term, votedFor)); // before anyone can count it
            }
            restartElectionTimer(now);
        }
        network.send(request.from(), new Message.GiveVote(settings.self(), term, false, granted));
    }

    private void answered(Message.GiveVote answer, long now) throws IOException {
        long asked = trial ? term + 1 : term;
        if (role != Role.CANDIDATE || !answer.granted() || answer.trial() != trial || answer.term() != asked) {
            return;
        }
        supporters.add(answer.from());
        if (supporters.size() < settings.majority()) {
            return;
        }
        if (trial) {
            stand(now);
        } else {
            lead(now);
        }
    }

    /** Asks for votes at once, without waiting for a leader to be silent or for a trial. */
    public void stand(long now) throws IOException {
        if (role == Role.LEADER) {
            return;
        }
        role = Role.CANDIDATE;
        leader = 0;
        answerDue = false; // it would claim to have accepted something in the new term
        trial = false;
        term++;
        votedFor = settings.self();
        votes.save(new Vote(term, votedFor));
        campaign(term, now);
    }

    /**
     * Asks a machine that has the whole log to take over, so that nobody has to wait until this one is
     * missed. This machine leads until the new one is elected.
     *
     * @return false if this machine does not lead or no other is ready
     */
    public boolean handOver(long now) {
        for (Peer peer : peers) {
            if (peer.stored == written.offset() && isReachable(peer, now)) {
                network.send(peer.id, new Message.TakeOver(settings.self(), term));
                return true;
            }
        }
        return false;
    }

    private void lead(long now) throws IOException {
        role = Role.LEADER;
        leader = settings.self();
        peers.clear();
        for (int id : settings.others()) {
            Peer peer = new Peer(id, written, now);
            peers.add(peer);
            send(peer, LogBlock.EMPTY, written, now); // stops the others from holding elections of their own
        }
        lastProposed = written.sequence();
        terms.begin(term, written);
        // Older records only become final together with one of this term.
        propose(latestTime, new Command.BeginTerm(term, settings.self()));
    }

    private void follow(long newTerm, int newLeader, long now) throws IOException {
        if (role == Role.LEADER) {
            terms.truncate(written.offset()); // in case not even the beginning of the term was written
            proposed.clear();
            peers.clear();
        }
        if (newTerm > term) {
            term = newTerm;
            votedFor = 0;
            votes.save(new Vote(term, 0));
        }
        role = Role.FOLLOWER;
        leader = newLeader;
        verified = Position.START;
        answerDue = false;
        restartElectionTimer(now);
    }

    // ---------------------------------------------------------------- messages

    public void receive(Message message, long now) throws IOException {
        boolean trialVote = message instanceof Message.AskVote ask && ask.trial()
                || message instanceof Message.GiveVote give && give.trial() && give.granted();
        if (message.term() > term && !trialVote) {
            follow(message.term(), 0, now);
        }
        switch (message) {
            case Message.AskVote request -> asked(request, now);
            case Message.GiveVote answer -> answered(answer, now);
            case Message.Append append -> append(append, now);
            case Message.Accepted accepted -> accepted(accepted, now);
            case Message.Rejected rejected -> rejected(rejected, now);
            case Message.TakeOver order -> {
                if (order.term() == term) {
                    stand(now);
                }
            }
        }
    }

    private void append(Message.Append append, long now) throws IOException {
        if (append.term() < term) {
            network.send(append.from(), rejection()); // tells an old leader that it no longer is one
            return;
        }
        if (role == Role.LEADER) {
            throw new IllegalStateException("Machine " + append.from() + " leads term " + term + " too");
        }
        if (role != Role.FOLLOWER || leader != append.from()) {
            follow(term, append.from(), now);
        }
        heardAt = now;
        restartElectionTimer(now);

        Position previous = append.previous();
        if (previous.offset() > written.offset() || terms.at(previous.offset()) != append.previousTerm()) {
            network.send(append.from(), rejection());
            return;
        }
        Position end = store(previous, append.records());
        if (end.offset() > verified.offset()) {
            verified = end;
        }
        committed = Math.max(committed, Math.min(append.committed(), verified.offset()));
        answerDue = true; // after the fsync
    }

    private Message.Rejected rejection() {
        return new Message.Rejected(settings.self(), term, written, terms.starts());
    }

    /** Adds the leader's records, replacing whatever contradicts them. Returns the end of the last one. */
    private Position store(Position previous, byte[] records) throws IOException {
        if (records.length == 0) {
            return previous;
        }
        // An old copy of a message may bring records that are here already. Removing them just to add them
        // again would briefly break the promise that they are stored.
        int known = (int) Math.min(records.length, written.offset() - previous.offset());
        if (known > 0) {
            byte[] present = LogBlock.bytes(log, previous.offset(), known);
            int same = 0;
            while (same < known && present[same] == records[same]) {
                same++;
            }
            if (same < known) {
                known = LogBlock.boundary(records, same);
                truncate(new Position(LogBlock.sequence(records, known) - 1, previous.offset() + known));
            }
        }
        if (known < records.length) {
            byte[] added = Arrays.copyOfRange(records, known, records.length);
            LogReader reader = LogReader.block(added, written.sequence());
            long start = written.offset();
            for (long before = 0; reader.next(); before = reader.offset()) {
                if (reader.begunTerm() > 0) {
                    terms.begin(reader.begunTerm(), new Position(reader.sequence() - 1, start + before));
                }
                latestTime = Math.max(latestTime, reader.timestamp());
            }
            if (reader.offset() != added.length) {
                throw new IOException("The leader sent an incomplete record");
            }
            write(ByteBuffer.wrap(added), reader.sequence());
            return written;
        }
        return new Position(LogBlock.sequence(records, LogBlock.boundary(records, records.length - 1)),
                previous.offset() + records.length);
    }

    private void truncate(Position end) throws IOException {
        if (end.offset() < committed) {
            throw new IllegalStateException("The leader wants to replace final records from byte " + end.offset()
                    + ", but everything up to " + committed + " is final");
        }
        log.truncate(end.offset());
        terms.truncate(end.offset());
        written = end;
        synced = Math.min(synced, end.offset());
        unsynced = true;
    }

    private void accepted(Message.Accepted accepted, long now) throws IOException {
        Peer peer = peer(accepted);
        if (peer == null) {
            return;
        }
        peer.heardAt = now;
        peer.stored = Math.max(peer.stored, accepted.end().offset());
        if (peer.next.offset() < accepted.end().offset()) {
            peer.next = accepted.end();
        }
        peer.probing = false;
        stream(peer, now);
        advance();
    }

    private void rejected(Message.Rejected rejected, long now) throws IOException {
        Peer peer = peer(rejected);
        if (peer == null) {
            return;
        }
        peer.heardAt = now;
        Position common = terms.common(written, rejected.terms(), rejected.end());
        if (common.offset() < peer.stored) {
            return; // sent before it stored more
        }
        peer.next = common;
        peer.resumedAt = common.offset();
        peer.probing = false;
        if (common.offset() < written.offset()) {
            stream(peer, now);
        } else {
            send(peer, LogBlock.EMPTY, peer.next, now); // it has more than the leader, and must drop it
        }
    }

    /** The sender, if this machine leads the term that the answer is about. */
    private Peer peer(Message answer) {
        if (role != Role.LEADER || answer.term() != term) {
            return null;
        }
        return peers.stream().filter(peer -> peer.id == answer.from()).findFirst().orElse(null);
    }

    private static byte[] copy(ByteBuffer bytes) {
        byte[] copy = new byte[bytes.remaining()];
        bytes.get(copy);
        return copy;
    }
}
