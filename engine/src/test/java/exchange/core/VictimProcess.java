package exchange.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A {@link CrashVictim} in a process of its own, and everything it has printed. */
final class VictimProcess {
    private static final int PATIENCE_SECONDS = 30;

    private final Process process;
    private final Thread reader;
    private final List<String> acknowledged = new ArrayList<>();
    private final CountDownLatch answered = new CountDownLatch(1);
    private volatile String state = "";
    private volatile long answeredAt;

    VictimProcess(Path directory, long seed, String... more) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xshare:auto",
                "-cp", System.getProperty("java.class.path"),
                CrashVictim.class.getName(), directory.toString(), Long.toString(seed)));
        command.addAll(List.of(more));
        process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        reader = Thread.ofPlatform().start(this::read);
    }

    private void read() {
        try (BufferedReader lines = process.inputReader()) {
            for (String line; (line = lines.readLine()) != null; ) {
                if (line.startsWith(CrashVictim.STATE)) {
                    state = line;
                } else if (line.endsWith("]")) { // or else the kill cut it short
                    acknowledged.add(line);
                    answeredAt = System.nanoTime();
                    answered.countDown();
                }
            }
        } catch (IOException e) {
            // The pipe breaks when the process dies.
        }
    }

    void awaitFirstAnswer() throws InterruptedException {
        if (!answered.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
            kill();
            throw new AssertionError("no answer within " + PATIENCE_SECONDS + " seconds");
        }
    }

    boolean hasAnswered() {
        return answered.getCount() == 0;
    }

    /** When it last answered, as {@link System#nanoTime}. Meaningless before the first answer. */
    long answeredAt() {
        return answeredAt;
    }

    /** The last state it printed. */
    String state() {
        return state;
    }

    /** Returns all commands it acknowledged. */
    List<String> kill() throws InterruptedException {
        if (!process.isAlive()) {
            throw new AssertionError("exited by itself with " + process.exitValue());
        }
        process.destroyForcibly().waitFor();
        reader.join();
        return acknowledged;
    }
}
