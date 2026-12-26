package exchange.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.engine.Command.ListInstrument;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Machines are updated one after the other, and nobody should have to wait for a timeout each time. */
@Timeout(60)
class HandOverTest {
    private static final int MACHINES = 3;
    /** So long that no election can be the result of a leader being missed. */
    private static final int ELECTION_MILLIS = 6_000;

    @TempDir
    Path directory;

    private final int[] ports = new int[MACHINES + 1];
    private final ExchangeCore[] machines = new ExchangeCore[MACHINES + 1];

    @Test
    void aLeaderThatStopsHandsOver() throws Exception {
        List<ServerSocket> free = new ArrayList<>();
        for (int id = 1; id <= MACHINES; id++) {
            free.add(new ServerSocket(0));
            ports[id] = free.getLast().getLocalPort();
        }
        for (ServerSocket socket : free) {
            socket.close();
        }
        for (int id = 1; id <= MACHINES; id++) {
            start(id);
        }
        int listed = 0;
        int leader = awaitLeader(40_000);
        for (int updates = 0; updates < 6; updates++) {
            machines[leader].submit(new ListInstrument("S" + listed++, "Some stock")).get();
            awaitCaughtUp(leader);
            machines[leader].close();
            machines[leader] = null;
            int next = awaitLeader(ELECTION_MILLIS / 3);
            assertEquals(listed, machines[next].query(engine -> engine.instruments().size()).get());
            start(leader);
            leader = next;
        }
        for (int id = 1; id <= MACHINES; id++) {
            machines[id].close();
        }
    }

    private void start(int id) throws IOException {
        Map<Integer, Supplier<InetSocketAddress>> others = new HashMap<>();
        for (int other = 1; other <= MACHINES; other++) {
            if (other != id) {
                var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), ports[other]);
                others.put(other, () -> address);
            }
        }
        var cluster = new ExchangeCore.Cluster(id, ports[id], others, ELECTION_MILLIS);
        Path own = Files.createDirectories(directory.resolve(Integer.toString(id)));
        machines[id] = ExchangeCore.start(
                ExchangeCore.Config.defaults(own), (sequence, time, events) -> {}, cluster, BatchMeter.NONE);
    }

    private int awaitLeader(long patienceMillis) throws InterruptedException {
        long started = System.nanoTime();
        while (System.nanoTime() - started < patienceMillis * 1_000_000) {
            for (int id = 1; id <= MACHINES; id++) {
                if (machines[id] != null && machines[id].leads()) {
                    return id;
                }
            }
            Thread.sleep(2);
        }
        throw new AssertionError("no leader within " + patienceMillis + " ms");
    }

    private void awaitCaughtUp(int leader) throws InterruptedException {
        for (int i = 0; i < 5_000; i++) {
            List<ClusterStatus.Other> others = machines[leader].cluster().others();
            if (!others.isEmpty() && others.stream().allMatch(other -> other.reachable() && other.behind() == 0)) {
                return;
            }
            Thread.sleep(2);
        }
        assertTrue(false, "the others did not catch up: " + machines[leader].cluster());
    }
}
