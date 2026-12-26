package exchange.browser;

import static exchange.browser.LocalCluster.body;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.log.VoteStore.Vote;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** What a visitor can do to the browser edition: kill machines and see that nothing is lost. */
class LocalClusterTest {

    /** Killed at any byte of the last write that was not flushed: everything flushed before it comes back. */
    @Test
    void aMachineAloneSurvivesBeingKilledAtAnyByte() throws Exception {
        LocalCluster cluster = new LocalCluster(1);
        cluster.leader().connect();
        cluster.join();
        for (int round = 0; round < 25; round++) {
            cluster.trade();
            cluster.leader().announceCrash();
            JsonNode before = cluster.page.getLast();
            int durable = cluster.logs[1].safe;
            cluster.place(cluster.key(), "QUILLO", "BUY", "LIMIT", 3_000, 1);
            int after = cluster.logs[1].safe;

            int survived = durable + cluster.random.nextInt(after - durable);
            cluster.kill(1);
            cluster.logs[1] = new MemoryStorage(cluster.logs[1], survived);
            cluster.start(1);
            JsonNode recovery = body(cluster.leader().system()).get("recovery");
            assertEquals(before.get("hash"), recovery.get("hash"));
            assertEquals(before.get("sequence"), recovery.get("lastSequence"));
            assertEquals(survived - durable, recovery.get("truncatedBytes").asInt());
            body(cluster.leader().session());
            cluster.leader().connect();
        }
    }

    @Test
    void theNextLeaderHasWhatTheLastOnePromised() throws Exception {
        LocalCluster cluster = new LocalCluster(3);
        cluster.join();
        String key = cluster.key();
        JsonNode answer = cluster.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3);
        body(answer);
        for (int round = 0; round < 12; round++) {
            int first = cluster.awaitLeader();
            cluster.leader().connect();
            cluster.trade();
            // Said by the leader about itself, without the others confirming it afterwards.
            cluster.machines.get(first).announceCrash();
            JsonNode farewell = cluster.page.getLast();
            cluster.kill(first);
            if (round % 4 == 3) { // everyone at once
                for (int id = 1; id <= 3; id++) {
                    cluster.kill(id);
                }
                for (int id = 1; id <= 3; id++) {
                    cluster.start(id);
                }
            }
            JsonNode moment = body(cluster.leader().moment(farewell.get("sequence").asLong(), 0));
            assertEquals(farewell.get("hash"), moment.get("hash"));
            assertEquals(answer, cluster.place(key, "NIMBLO", "BUY", "LIMIT", 10_000, 3), "a retry");
            if (!cluster.machines.containsKey(first)) {
                assertNotEquals(first, cluster.awaitLeader());
                cluster.start(first);
            }
            cluster.pass(3_000);
            for (int id = 1; id <= 3; id++) {
                assertEquals(cluster.status(1).get("sequence"), cluster.status(id).get("sequence"));
                assertArrayEquals(cluster.logs[1].toByteArray(), cluster.logs[id].toByteArray());
            }
        }
    }

    @Test
    void withoutAMajorityNothingIsAnswered() throws Exception {
        LocalCluster cluster = new LocalCluster(3);
        cluster.join();
        int leader = cluster.awaitLeader();
        cluster.kill(leader % 3 + 1);
        cluster.kill((leader + 1) % 3 + 1);
        LocalExchange last = cluster.machines.get(leader);
        assertEquals(null, cluster.ask(id -> last.place(id, cluster.key(), "NIMBLO", "BUY", "MARKET", 0, 1)));
        cluster.pass(3_000);
        assertFalse(cluster.status(leader).get("leads").asBoolean(), "nobody follows it any more");
        assertEquals(503, LocalCluster.read(last.system()).get("status").asInt());
        cluster.start(leader % 3 + 1);
        body(cluster.place(cluster.key(), "NIMBLO", "BUY", "MARKET", 0, 1));
    }

    @Test
    void aHalfWrittenVoteWasNeverGiven() throws Exception {
        MemoryStorage file = new MemoryStorage();
        VoteLog votes = new VoteLog(file);
        assertEquals(Vote.NONE, votes.load());
        votes.save(new Vote(1, 2));
        votes.save(new Vote(7, 3));
        assertEquals(new Vote(7, 3), votes.load());
        for (int bytes = 16; bytes < 32; bytes++) {
            MemoryStorage torn = new MemoryStorage(file, bytes);
            assertEquals(new Vote(1, 2), new VoteLog(torn).load());
            new VoteLog(torn).save(new Vote(8, 1));
            assertEquals(new Vote(8, 1), new VoteLog(torn).load());
        }
        assertTrue(file.size() == 32);
    }
}
