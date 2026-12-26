package exchange.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Result;
import exchange.engine.StateCodec;
import exchange.log.LogReader;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Three real processes that talk over TCP, killed under load: usually the leader, sometimes a follower,
 * sometimes all at once. The simulated clusters try far more situations, and this shows that the threads,
 * sockets and files around the same code work too.
 */
@Execution(ExecutionMode.CONCURRENT)
class ClusterCrashTest {
    private static final int MACHINES = 3;
    private static final int KILLS = 12;
    private static final long PATIENCE_NANOS = 30_000_000_000L;

    @TempDir
    Path directory;

    private final VictimProcess[] machines = new VictimProcess[MACHINES];
    private final List<String> acknowledged = new ArrayList<>();
    private final String[] ports = new String[MACHINES];

    @AfterEach
    void stop() throws InterruptedException {
        for (int i = 0; i < MACHINES; i++) {
            kill(i);
        }
    }

    @RepeatedTest(2)
    @Timeout(180)
    void everyAcknowledgedCommandSurvivesOnAllMachines() throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        List<ServerSocket> free = new ArrayList<>();
        for (int i = 0; i < MACHINES; i++) {
            free.add(new ServerSocket(0));
            ports[i] = Integer.toString(free.get(i).getLocalPort());
        }
        for (ServerSocket socket : free) {
            socket.close();
        }
        for (int i = 0; i < MACHINES; i++) {
            start(i, random);
        }

        List<Long> takeovers = new ArrayList<>();
        int leader = awaitAnswerSince(System.nanoTime());
        for (int kills = 0; kills < KILLS; kills++) {
            Thread.sleep(random.nextInt(500));
            leader = awaitAnswerSince(System.nanoTime());
            int choice = random.nextInt(10);
            if (choice == 0) {
                for (int i = 0; i < MACHINES; i++) {
                    kill(i);
                }
            } else {
                int victim = choice < 7 ? leader : (leader + 1 + random.nextInt(MACHINES - 1)) % MACHINES;
                long killed = System.nanoTime();
                kill(victim);
                // Half the time it stays away until the others have moved on, else it may win right back.
                if (victim == leader && random.nextBoolean()) {
                    int next = awaitAnswerSince(killed);
                    takeovers.add((machines[next].answeredAt() - killed) / 1_000_000);
                }
            }
            for (int i = 0; i < MACHINES; i++) {
                if (machines[i] == null) {
                    start(i, random);
                }
            }
        }
        awaitAnswerSince(System.nanoTime());

        // Without load, all three must arrive at the same state.
        for (int i = 0; i < MACHINES; i++) {
            kill(i);
        }
        for (int i = 0; i < MACHINES; i++) {
            machines[i] = victim(i, 0);
        }
        String state = awaitSameState();
        for (int i = 0; i < MACHINES; i++) {
            kill(i);
        }
        for (int i = 1; i < MACHINES; i++) {
            assertArrayEquals(Files.readAllBytes(log(0)), Files.readAllBytes(log(i)));
        }

        Engine replay = new Engine();
        Set<String> answers = new HashSet<>();
        try (LogReader reader = LogReader.open(log(0))) {
            while (reader.next()) {
                Command command = reader.command();
                Result result = replay.apply(reader.sequence(), reader.timestamp(), command, event -> {});
                answers.add(CrashVictim.describe(command, result));
            }
        }
        assertEquals(state, CrashVictim.STATE + replay.lastSequence() + " " + StateCodec.hash(replay));
        for (String line : acknowledged) {
            assertTrue(answers.contains(line), () -> "seed " + seed + " lost or changed: " + line);
        }
        assertTrue(acknowledged.size() > 1_000, "too little load to mean anything: " + acknowledged.size());
        System.out.printf("%d kills in a cluster, %d acknowledged commands, milliseconds until another machine"
                + " answered: %s%n", KILLS, acknowledged.size(), takeovers);
    }

    private Path log(int machine) {
        return directory.resolve(Integer.toString(machine)).resolve("commands.log");
    }

    private void start(int machine, Random random) throws IOException {
        machines[machine] = victim(machine, 1 + random.nextLong(Long.MAX_VALUE));
    }

    private VictimProcess victim(int machine, long seed) throws IOException {
        String[] more = new String[1 + MACHINES];
        more[0] = Integer.toString(machine + 1);
        System.arraycopy(ports, 0, more, 1, MACHINES);
        return new VictimProcess(directory.resolve(Integer.toString(machine)), seed, more);
    }

    private void kill(int machine) throws InterruptedException {
        if (machines[machine] != null) {
            acknowledged.addAll(machines[machine].kill());
            machines[machine] = null;
        }
    }

    /** Returns the machine that acknowledged something after this time, which makes it the leader. */
    private int awaitAnswerSince(long time) throws InterruptedException {
        for (long giveUp = System.nanoTime() + PATIENCE_NANOS; System.nanoTime() < giveUp; Thread.sleep(1)) {
            for (int i = 0; i < MACHINES; i++) {
                VictimProcess machine = machines[i];
                if (machine != null && machine.hasAnswered() && machine.answeredAt() > time) {
                    return i;
                }
            }
        }
        throw new AssertionError("the cluster stopped answering");
    }

    private String awaitSameState() throws InterruptedException {
        for (long giveUp = System.nanoTime() + PATIENCE_NANOS; System.nanoTime() < giveUp; Thread.sleep(100)) {
            String state = machines[0].state();
            // More than once, because the last machine may still be about to win an election.
            boolean same = !state.isEmpty();
            for (int checks = 0; same && checks < 10; checks++) {
                for (VictimProcess machine : machines) {
                    same &= machine.state().equals(state);
                }
                Thread.sleep(50);
            }
            if (same) {
                return state;
            }
        }
        throw new AssertionError("the machines did not agree: " + machines[0].state() + ", " + machines[1].state()
                + ", " + machines[2].state());
    }
}
