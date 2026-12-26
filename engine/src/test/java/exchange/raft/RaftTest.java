package exchange.raft;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command.CloseAccount;
import exchange.log.LogReader;
import exchange.log.Position;
import exchange.log.Terms;
import exchange.log.VoteStore.Vote;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Situations that random simulation reaches too rarely, played out by hand with three machines. */
class RaftTest {
    private static final int ELECTION = 1_000;

    private record Sent(int from, int to, Message message) {}

    private final SimulatedDisk[] disks = new SimulatedDisk[4];
    private final Raft[] machines = new Raft[4];
    private final List<Sent> wire = new ArrayList<>();
    private long now;

    @BeforeEach
    void startThree() throws IOException {
        for (int id = 1; id <= 3; id++) {
            disks[id] = new SimulatedDisk(new Random(id), 0);
            start(id);
        }
    }

    private void start(int id) throws IOException {
        Terms terms = new Terms();
        LogReader reader = LogReader.over(disks[id], 0, 0);
        for (long before = reader.offset(); reader.next(); before = reader.offset()) {
            if (reader.begunTerm() > 0) {
                terms.begin(reader.begunTerm(), new Position(reader.sequence() - 1, before));
            }
        }
        // One byte per block means one record per message.
        machines[id] = new Raft(new Raft.Settings(id, List.of(id % 3 + 1, (id + 1) % 3 + 1), ELECTION, 100, 1),
                disks[id], new Position(reader.sequence(), reader.offset()), terms, Position.START.offset(), 0,
                disks[id],
                (to, message) -> wire.add(new Sent(id, to, message)), new Random(id), now);
    }

    /** Delivers messages, and the answers to them, until nothing more happens. All others are lost. */
    private void deliver(Predicate<Sent> which) throws IOException {
        while (!wire.isEmpty()) {
            Sent sent = wire.removeFirst();
            if (which.test(sent)) {
                machines[sent.to].receive(sent.message, now);
                machines[sent.to].flush(now);
            }
        }
    }

    private static Predicate<Sent> between(int a, int b) {
        return sent -> sent.from == a && sent.to == b || sent.from == b && sent.to == a;
    }

    /** Lets a machine run for leader, with only these messages arriving. */
    private void run(int id, Predicate<Sent> arriving) throws IOException {
        now += 2 * ELECTION;
        machines[id].tick(now);
        machines[id].flush(now);
        deliver(arriving);
    }

    /** The first tries may only teach it that it no longer leads, or that there was a newer term. */
    private void elect(int id, Predicate<Sent> arriving) throws IOException {
        for (int tries = 0; tries < 4 && (tries == 0 || machines[id].role() != Raft.Role.LEADER); tries++) {
            run(id, arriving);
        }
        assertEquals(Raft.Role.LEADER, machines[id].role());
    }

    private void heartbeat(int id, Predicate<Sent> arriving) throws IOException {
        now += 100;
        machines[id].tick(now);
        machines[id].flush(now);
        deliver(arriving);
    }

    private long propose(int id) throws IOException {
        machines[id].propose(now, new CloseAccount(id));
        machines[id].flush(now);
        return machines[id].written().offset();
    }

    private static boolean isVote(Sent sent) {
        return sent.message instanceof Message.AskVote || sent.message instanceof Message.GiveVote;
    }

    @Test
    void aRecordIsFinalOnceTwoOfThreeHaveIt() throws IOException {
        run(1, sent -> true);
        assertEquals(Raft.Role.LEADER, machines[1].role());
        long end = propose(1);
        assertTrue(machines[1].committed() < end, "only one disk has it");
        deliver(between(1, 2));
        assertEquals(end, machines[1].committed());
        assertTrue(machines[2].committed() < end, "not told yet");
        heartbeat(1, between(1, 2));
        assertEquals(end, machines[2].committed());
    }

    /** Figure 8 of the Raft paper: a record on a majority of the disks that can still be lost. */
    @Test
    void aRecordOfAnOlderTermIsNotFinalJustBecauseAMajorityHasIt() throws IOException {
        run(1, sent -> true);
        heartbeat(1, sent -> true);
        long before = machines[1].written().offset();
        long older = propose(1);
        deliver(sent -> false); // only machine 1 has it

        elect(2, sent -> between(2, 3).test(sent) && isVote(sent)); // leads, but nobody hears about it

        now += 5 * ELECTION;
        start(1);
        elect(1, sent -> between(1, 3).test(sent) && isVote(sent));
        heartbeat(1, sent -> between(1, 3).test(sent) && !(sent.message instanceof Message.Append append
                && append.previous().offset() >= older && append.records().length > 0));
        // The old record arrived, the new leader's first one did not.
        assertEquals(older, machines[3].written().offset());
        assertTrue(machines[1].committed() < older, "two of three have it, and yet it is not final");

        elect(2, sent -> between(2, 3).test(sent)); // because this can happen
        assertTrue(machines[2].committed() > before, "a different history is final now");
        assertArrayEquals(disks[2].bytes(0, (int) disks[2].size()), disks[3].bytes(0, (int) disks[3].size()));

        start(1);
        heartbeat(2, sent -> true);
        assertArrayEquals(disks[2].bytes(0, (int) disks[2].size()), disks[1].bytes(0, (int) disks[1].size()));
    }

    @Test
    void aMachineThatWasCutOffDoesNotDisturbTheOthers() throws IOException {
        run(1, sent -> true);
        long term = machines[1].term();
        for (int i = 0; i < 30; i++) { // machine 3 hears nothing for a long time and wants an election
            machines[3].tick(now); // it can ask, but hears no answer
            heartbeat(1, sent -> between(1, 2).test(sent) || isVote(sent) && sent.to != 3);
        }
        assertEquals(Raft.Role.CANDIDATE, machines[3].role());
        heartbeat(1, sent -> true);
        assertEquals(term, machines[1].term());
        assertEquals(Raft.Role.LEADER, machines[1].role());
        assertEquals(Raft.Role.FOLLOWER, machines[3].role());
    }

    @Test
    void aLeaderThatHearsFromNobodyStepsDown() throws IOException {
        run(1, sent -> true);
        now += 3 * ELECTION;
        machines[1].tick(now);
        assertEquals(Raft.Role.FOLLOWER, machines[1].role());
        assertThrows(IllegalStateException.class, () -> machines[1].propose(now, new CloseAccount(1)));
    }

    @Test
    void anOldCopyOfAMessageTakesNothingBack() throws IOException {
        run(1, sent -> true);
        propose(1);
        List<Sent> old = List.copyOf(wire);
        deliver(sent -> true);
        long end = propose(1);
        deliver(sent -> true);
        assertEquals(end, machines[2].written().offset());
        for (Sent sent : old) {
            machines[sent.to].receive(sent.message, now);
            machines[sent.to].flush(now);
        }
        assertEquals(end, machines[2].written().offset());
        assertEquals(end, machines[3].written().offset());
    }

    @Test
    void aLostVoteOrAForeignLogIsRefused() throws IOException {
        run(1, sent -> true);
        disks[2].save(Vote.NONE);
        assertTrue(assertThrows(IOException.class, () -> start(2)).getMessage().contains("vote twice"));

        SimulatedDisk alone = new SimulatedDisk(new Random(0), 0);
        Raft single = new Raft(Raft.Settings.ALONE, alone, Position.START, new Terms(),
                Position.START.offset(), 0, alone, null, new Random(0), 0);
        single.propose(0, new CloseAccount(1));
        single.flush(0);
        assertEquals(alone.size(), single.committed());
        disks[3] = alone;
        assertTrue(assertThrows(IOException.class, () -> start(3)).getMessage().contains("ran alone"));
    }
}
