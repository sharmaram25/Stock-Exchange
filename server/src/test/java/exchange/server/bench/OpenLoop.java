package exchange.server.bench;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * Sends requests on a fixed timetable, whether or not earlier ones have been answered, and measures each
 * from the moment it was <em>due</em>. A generator that waits for answers, or that measures from the
 * moment it got round to sending, hides exactly the delays that matter (coordinated omission).
 */
final class OpenLoop {
    record Outcome(int offered, double answeredPerSecond, double p50, double p99, double p999, double max, int failed) {
        static final String HEADER = "| Offered/s | Completed/s | p50 ms | p99 ms | p99.9 ms | max ms | Refused |\n"
                + "|---:|---:|---:|---:|---:|---:|---:|";

        @Override
        public String toString() {
            return "| %,d | %,.0f | %.2f | %.2f | %.2f | %.2f | %d |".formatted(
                    offered, answeredPerSecond, p50, p99, p999, max, failed);
        }
    }

    private OpenLoop() {}

    /** The load steps given on the command line, or the usual ones. */
    static int[] rates(String[] args, int... usual) {
        return args.length == 0 ? usual : Arrays.stream(args[0].split(",")).mapToInt(Integer::parseInt).toArray();
    }

    /** @param send starts request number n and completes with whether it succeeded */
    static Outcome run(int perSecond, int seconds, IntFunction<CompletableFuture<Boolean>> send) {
        int count = perSecond * seconds;
        long[] latencies = new long[count];
        AtomicInteger failed = new AtomicInteger();
        CompletableFuture<?>[] answers = new CompletableFuture<?>[count];
        long start = System.nanoTime() + 50_000_000;
        for (int i = 0; i < count; i++) {
            long due = start + (long) (i * 1e9 / perSecond);
            while (System.nanoTime() < due) {
                Thread.onSpinWait(); // sleeping can overshoot by many milliseconds, which would count as latency
            }
            int request = i;
            CompletableFuture<Boolean> answer;
            try {
                answer = send.apply(i);
            } catch (RuntimeException refused) {
                answer = CompletableFuture.completedFuture(false);
            }
            answers[i] = answer.handle((ok, error) -> {
                latencies[request] = System.nanoTime() - due;
                if (error != null || !ok) {
                    failed.incrementAndGet();
                }
                return null;
            });
        }
        CompletableFuture.allOf(answers).join();
        double elapsed = (System.nanoTime() - start) / 1e9;
        Arrays.sort(latencies);
        return new Outcome(perSecond, (count - failed.get()) / elapsed, at(latencies, 0.5), at(latencies, 0.99), at(latencies, 0.999),
                latencies[count - 1] / 1e6, failed.get());
    }

    private static double at(long[] sorted, double quantile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(sorted.length * quantile) - 1)] / 1e6;
    }
}
