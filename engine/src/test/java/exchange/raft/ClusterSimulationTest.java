package exchange.raft;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hundreds of clusters, each with a different history of crashes, lost writes, cut networks and unreliable
 * messages. {@code -Dseeds=100000} runs more, {@code -Dseed=42} repeats one.
 */
class ClusterSimulationTest {
    private static final long MILLIS = 30_000;

    @Test
    @Timeout(3_600)
    void nothingAnsweredIsEverLost() {
        Long only = Long.getLong("seed");
        long count = Long.getLong("seeds", 1_000);
        long start = only != null ? only : System.nanoTime();
        SimulatedCluster.Statistics total = LongStream.range(start, start + (only != null ? 1 : count)).parallel()
                .mapToObj(seed -> {
                    SimulatedCluster cluster = new SimulatedCluster(seed, seed % 4 == 0 ? 5 : 3);
                    cluster.run(MILLIS);
                    return cluster.statistics;
                })
                .collect(SimulatedCluster.Statistics::new, SimulatedCluster.Statistics::add,
                        SimulatedCluster.Statistics::add);
        System.out.println(count + " clusters: " + total);
        if (only == null) { // a simulation in which little goes wrong proves little
            assertAll(
                    () -> assertTrue(total.answers > count * 100, "too few answers"),
                    () -> assertTrue(total.elections > count * 3, "too few elections"),
                    () -> assertTrue(total.crashesInside > count / 2, "too few crashes inside a disk operation"),
                    () -> assertTrue(total.tornWrites > count / 20, "too few torn writes"),
                    () -> assertTrue(total.rollbacks > count / 4, "too few records taken back"),
                    () -> assertTrue(total.unknownAnswers > count / 4, "too few unknown answers"));
        }
    }
}
