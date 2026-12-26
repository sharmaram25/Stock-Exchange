package exchange.replica;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.core.CrashVictim;
import exchange.core.ExchangeCore;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Engine;
import exchange.engine.Result;
import exchange.engine.StateCodec;
import exchange.log.LogReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Losing a machine, disk and all. A primary's directory is never looked at again once a standby took over. */
class FailoverTest {
    private static final int FAILOVERS = 8;

    @TempDir
    Path machines;

    @Test
    @Timeout(120)
    void everyAcknowledgedCommandIsOnTheStandby() throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        Path primary = machines.resolve("0");
        Set<String> promised = new HashSet<>();
        int failovers = 0;
        for (int round = 1; failovers < FAILOVERS; round++) {
            Path next = machines.resolve(Integer.toString(round));
            int port = freePort();
            Follower standby = new Follower(next, port);
            promised.addAll(CrashVictim.runAndKill(primary, random, Integer.toString(port)));
            boolean complete = standby.standby.complete();
            standby.promote();
            if (!complete) {
                continue; // still copying when the primary died, and it knows: the primary has to come back
            }
            failovers++;

            Set<String> answers = new HashSet<>();
            Engine replay = new Engine();
            try (LogReader reader = LogReader.open(next.resolve("commands.log"))) {
                while (reader.next()) {
                    var command = reader.command();
                    Result result = replay.apply(reader.sequence(), reader.timestamp(), command, event -> {});
                    answers.add(CrashVictim.describe(command, result));
                }
            }
            for (String line : promised) {
                assertTrue(answers.contains(line), () -> "seed " + seed + " lost: " + line);
            }
            try (ExchangeCore core = ExchangeCore.start(config(next), (sequence, time, events) -> {})) {
                assertEquals(StateCodec.hash(replay), core.recovery().hash());
                assertEquals(replay.lastSequence(), core.recovery().snapshotSequence(), "should start from its snapshot");
            }
            primary = next; // the promoted machine is the next one to lose
        }
        assertTrue(promised.size() > 1_000, "too little load to mean anything: " + promised.size());
        System.out.printf("%d failovers, %d acknowledged commands, all on the last machine%n", failovers, promised.size());
    }

    @Test
    @Timeout(60)
    void carriesOnAloneAndTakesTheStandbyBack() throws Exception {
        try (ExchangeCore core = start("a", false)) {
            assertEquals(Replicator.State.ALONE, core.replicator().state());
            list(core, "ONE").get(5, TimeUnit.SECONDS);

            Follower standby = new Follower(machines.resolve("b"), core.replicator().port());
            await(() -> core.replicator().state() == Replicator.State.IN_SYNC);
            long both = list(core, "TWO").get(5, TimeUnit.SECONDS).sequence();
            assertEquals(both, standby.standby.sequence());
            standby.promote();

            list(core, "THREE").get(5, TimeUnit.SECONDS);
            assertEquals(Replicator.State.ALONE, core.replicator().state());
            Follower again = new Follower(machines.resolve("b"), core.replicator().port());
            await(() -> core.replicator().state() == Replicator.State.IN_SYNC && again.standby.sequence() == 3);
            again.promote();
        }
    }

    @Test
    @Timeout(60)
    void withARequiredStandbyNothingIsAnsweredWithoutOne() throws Exception {
        try (ExchangeCore core = start("a", true)) {
            CompletableFuture<Result> answer = list(core, "ONE");
            assertThrows(TimeoutException.class, () -> answer.get(1_500, TimeUnit.MILLISECONDS));
            Follower standby = new Follower(machines.resolve("b"), core.replicator().port());
            assertTrue(answer.get(10, TimeUnit.SECONDS).accepted());
            assertEquals(1, standby.standby.sequence());
            standby.promote();
        }
    }

    /** The old primary comes back with a command nobody else has. It must not be merged or overwritten. */
    @Test
    @Timeout(60)
    void aLogWithAnotherHistoryIsRefused() throws Exception {
        try (ExchangeCore old = start("old", false)) {
            list(old, "ONLY-HERE").get();
        }
        byte[] before = Files.readAllBytes(machines.resolve("old").resolve("commands.log"));
        try (ExchangeCore core = start("new", false)) {
            list(core, "ONE").get();
            list(core, "TWO").get();
            Follower stranger = new Follower(machines.resolve("old"), core.replicator().port());
            var refused = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> stranger.following.get(10, TimeUnit.SECONDS));
            assertTrue(refused.getCause() instanceof Standby.DivergedException, refused::toString);
            stranger.standby.close();
            assertFalse(core.replicator().state() == Replicator.State.IN_SYNC);
        }
        assertArrayEquals(before, Files.readAllBytes(machines.resolve("old").resolve("commands.log")));
    }

    /** A standby on a thread of its own. */
    private static final class Follower {
        final Standby standby;
        final AtomicBoolean promoted = new AtomicBoolean();
        final CompletableFuture<Void> following = new CompletableFuture<>();

        Follower(Path directory, int port) throws Exception {
            standby = new Standby(directory);
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    standby.follow(() -> new InetSocketAddress("localhost", port), silence -> promoted.get());
                    following.complete(null);
                } catch (Throwable e) {
                    following.completeExceptionally(e);
                }
            });
        }

        void promote() throws Exception {
            promoted.set(true);
            following.get(10, TimeUnit.SECONDS);
            standby.close();
        }
    }

    private ExchangeCore start(String machine, boolean required) throws Exception {
        return ExchangeCore.start(config(machines.resolve(machine)), (sequence, time, events) -> {},
                new ExchangeCore.ReplicaSettings(0, required), (commands, syncNanos, confirmNanos) -> {});
    }

    private static ExchangeCore.Config config(Path directory) {
        var defaults = ExchangeCore.Config.defaults(directory);
        return new ExchangeCore.Config(directory, defaults.queueCapacity(), defaults.maxBatch(),
                defaults.snapshotEvery(), 0, defaults.clock(), problem -> { });
    }

    private static CompletableFuture<Result> list(ExchangeCore core, String symbol) {
        return core.submit(new ListInstrument(symbol, symbol));
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            Thread.sleep(5);
        }
    }
}
