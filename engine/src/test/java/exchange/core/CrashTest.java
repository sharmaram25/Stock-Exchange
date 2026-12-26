package exchange.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Result;
import exchange.engine.StateCodec;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * Kills an exchange process at random moments under load, over and over on the same data. Runs three such
 * histories side by side.
 */
@Execution(ExecutionMode.CONCURRENT)
class CrashTest {
    private static final int KILLS = 10;

    @TempDir
    Path directory;

    @RepeatedTest(3)
    @Timeout(180)
    void everyAcknowledgedCommandSurvivesBeingKilled() throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        String context = "seed " + seed;
        long acknowledgedInTotal = 0;
        long snapshotsUsed = 0;

        for (int round = 0; round < KILLS; round++) {
            VictimProcess victim = new VictimProcess(directory, 1 + random.nextLong(Long.MAX_VALUE));
            if (random.nextInt(3) > 0) {
                victim.awaitFirstAnswer(); // while trading
            } // else probably while it starts and recovers
            Thread.sleep(random.nextInt(600));
            List<String> acknowledged = victim.kill();
            acknowledgedInTotal += acknowledged.size();

            // A clean replay of the whole log, ignoring snapshots.
            Engine replay = new Engine();
            List<Command> commands = new ArrayList<>();
            Set<String> answers = new HashSet<>();
            if (Files.exists(directory.resolve("commands.log"))) {
                try (LogReader reader = LogReader.open(directory.resolve("commands.log"))) {
                    while (reader.next()) {
                        Command command = reader.command();
                        Result result = replay.apply(reader.sequence(), reader.timestamp(), command, event -> {});
                        commands.add(command);
                        answers.add(CrashVictim.describe(command, result));
                    }
                }
            }
            for (String line : acknowledged) {
                assertTrue(answers.contains(line), () -> context + " lost or changed: " + line);
            }

            try (DataDirectory data = DataDirectory.open(directory)) {
                DataDirectory.Recovered recovered = data.recover();
                recovered.log().close();
                assertEquals(StateCodec.hash(replay), recovered.report().hash(), context);
                snapshotsUsed += recovered.report().snapshotSequence() > 0 ? 1 : 0;
                assertRetriesReturnTheOriginalAnswer(recovered.engine(), commands, answers, random);
            }
        }
        assertTrue(acknowledgedInTotal > 1_000, "too little load to mean anything: " + acknowledgedInTotal);
        assertTrue(snapshotsUsed > 0, "no recovery used a snapshot");
        System.out.printf("%d kills, %d acknowledged commands, %d recoveries from a snapshot%n",
                KILLS, acknowledgedInTotal, snapshotsUsed);
    }

    private void assertRetriesReturnTheOriginalAnswer(
            Engine engine, List<Command> commands, Set<String> answers, Random random) {
        for (int i = 0; i < 50 && !commands.isEmpty(); i++) {
            Command command = commands.get(random.nextInt(commands.size()));
            if (command instanceof Command.Trader) {
                Result retried = engine.apply(engine.lastSequence() + 1, engine.lastTimestamp(), command, event -> {
                    throw new AssertionError("a retry must not change anything, but caused " + event);
                });
                assertTrue(answers.contains(CrashVictim.describe(command, retried)));
            }
        }
    }
}
