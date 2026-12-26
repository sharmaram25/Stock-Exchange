package exchange.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Engine;
import exchange.engine.OrderType;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import exchange.log.LogReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ExchangeCoreTest {
    @TempDir
    Path directory;

    private final AtomicReference<Throwable> fatal = new AtomicReference<>();

    private ExchangeCore.Config config(int queue, long snapshotEvery, long minFreeBytes) {
        return new ExchangeCore.Config(directory, queue, 64, snapshotEvery, minFreeBytes, () -> 1_000, fatal::set);
    }

    @Test
    void nothingIsPublishedBeforeItIsReadableFromTheLog() throws Exception {
        List<Long> readable = new ArrayList<>();
        try (ExchangeCore core = ExchangeCore.start(config(100, 1_000, 0), (sequence, time, events) -> {
            try (LogReader reader = LogReader.open(directory.resolve("commands.log"))) {
                while (reader.sequence() < sequence && reader.next()) {}
                readable.add(reader.sequence());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        })) {
            for (int i = 0; i < 20; i++) {
                core.submit(new ListInstrument("S" + i, "Name")).get();
            }
        }
        assertEquals(java.util.stream.LongStream.rangeClosed(1, 20).boxed().toList(), readable);
    }

    @Test
    void stateAndRetriesSurviveARestart() throws Exception {
        Result original;
        String hash;
        Command.PlaceOrder order;
        try (ExchangeCore core = ExchangeCore.start(config(100, 2, 0), (s, t, e) -> {})) {
            core.submit(new ListInstrument("ACME", "Acme")).get();
            long account =
                    core.submit(new OpenAccount(AccountKind.GUEST, "g", 500, List.of(), 10)).get().sequence();
            order = new Command.PlaceOrder(account, UUID.randomUUID(), 0, Side.BUY, OrderType.LIMIT, 10, 5);
            original = core.submit(order).get();
            hash = core.query(StateCodec::hash).get();
        }
        try (ExchangeCore core = ExchangeCore.start(config(100, 2, 0), (s, t, e) -> {})) {
            assertEquals(hash, core.recovery().hash());
            assertEquals(original, core.submit(order).get());
        }
    }

    @Test
    void fullQueueRefusesWithoutLogging() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExchangeCore core = ExchangeCore.start(config(2, 1_000, 0), (s, t, e) -> {})) {
            core.query(engine -> {
                blocked.countDown();
                try {
                    return release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            blocked.await();
            core.submit(new ListInstrument("A", "A"));
            CompletableFuture<Result> second = core.submit(new ListInstrument("B", "B"));
            var refusal = assertThrows(
                    ExchangeUnavailableException.class, () -> core.submit(new ListInstrument("C", "C")));
            assertTrue(refusal.getMessage().contains("busy"));
            release.countDown();
            assertEquals(2, second.get().sequence());
            assertEquals(2, core.durable().sequence());
        }
    }

    @Test
    void queriesSeeExactlyWhatTheLogWouldRecover() throws Exception {
        try (ExchangeCore core = ExchangeCore.start(config(1_000, 1_000, 0), (s, t, e) -> {})) {
            List<CompletableFuture<Boolean>> matches = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                core.submit(new ListInstrument("S" + i, "Name"));
                matches.add(core.query(engine -> engine.lastSequence() == core.durable().sequence()));
            }
            for (var match : matches) {
                assertTrue(match.get());
            }
        }
    }

    @Test
    void snapshotsAreWrittenInTheBackgroundAndMatchTheLiveState() throws Exception {
        String hash;
        long last;
        try (ExchangeCore core = ExchangeCore.start(config(1_000, 50, 0), (s, t, e) -> {})) {
            for (int i = 0; i < 175; i++) {
                core.submit(new ListInstrument("S" + i, "Name")).get();
            }
            while (core.data().snapshots().latest(Long.MAX_VALUE).isEmpty()) {
                Thread.sleep(5);
            }
            hash = core.query(StateCodec::hash).get();
            last = core.query(Engine::lastSequence).get();
        }
        try (ExchangeCore core = ExchangeCore.start(config(1_000, 50, 0), (s, t, e) -> {})) {
            assertTrue(core.recovery().snapshotSequence() >= 50);
            assertEquals(last - core.recovery().snapshotSequence(), core.recovery().replayed());
            assertEquals(hash, core.recovery().hash());
        }
    }

    @Test
    void lowDiskSpaceRefusesCommandsButAnswersQueries() throws Exception {
        try (ExchangeCore core = ExchangeCore.start(config(10, 1_000, Long.MAX_VALUE), (s, t, e) -> {})) {
            assertThrows(ExchangeUnavailableException.class, () -> core.submit(new ListInstrument("A", "A")));
            assertEquals(0, core.query(Engine::lastSequence).get());
        }
    }

    @Test
    void writeFailureStopsTheExchangeWithoutAcknowledging() throws Exception {
        try (ExchangeCore core = ExchangeCore.start(config(10, 1_000, 0), (s, t, e) -> {})) {
            core.submit(new ListInstrument("A", "A")).get();
            // Interrupting a thread during file I/O closes the file, which makes the next write fail.
            Thread writer = Thread.getAllStackTraces().keySet().stream()
                    .filter(thread -> thread.getName().equals("exchange-writer")).findFirst().orElseThrow();
            core.query(engine -> {
                writer.interrupt();
                return null;
            }).get();
            CompletableFuture<Result> doomed;
            try {
                doomed = core.submit(new ListInstrument("B", "B"));
            } catch (ExchangeUnavailableException alreadyStopped) {
                doomed = CompletableFuture.failedFuture(alreadyStopped);
            }
            assertThrows(ExecutionException.class, doomed::get);
            while (fatal.get() == null) {
                Thread.sleep(1);
            }
            assertThrows(ExchangeUnavailableException.class, () -> core.submit(new ListInstrument("C", "C")));
        }
        assertNotNull(fatal.get());
    }
}
