package exchange.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Result;
import exchange.engine.StateCodec;
import exchange.log.DataDirectory;
import exchange.log.LogReader;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** Kills an exchange process at random moments under load, over and over on the same data. Runs three such histories side by side. */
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
            List<String> acknowledged = runAndKill(random);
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

    /** Returns the acknowledgements read from the process before it died. */
    private List<String> runAndKill(Random random) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xshare:auto",
                        "-cp", System.getProperty("java.class.path"),
                        CrashVictim.class.getName(), directory.toString(), Long.toString(random.nextLong()))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        List<String> acknowledged = new ArrayList<>();
        Thread reader = Thread.ofPlatform().start(() -> {
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    acknowledged.add(line);
                }
            } catch (IOException e) {
                // The pipe breaks when the process dies.
            }
        });
        // Long enough to usually be trading, short enough to sometimes hit startup and recovery.
        assertTrue(!process.waitFor(150 + random.nextInt(900), TimeUnit.MILLISECONDS), "exited by itself");
        process.destroyForcibly().waitFor();
        reader.join();
        if (!acknowledged.isEmpty() && !acknowledged.getLast().endsWith("]")) {
            acknowledged.removeLast(); // the kill cut this line short
        }
        return acknowledged;
    }
}
