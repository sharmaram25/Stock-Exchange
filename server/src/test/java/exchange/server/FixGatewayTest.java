package exchange.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import exchange.server.fix.FixGateway;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** The gateway as a trading firm's software sees it: bytes on a socket. Bots are off. */
@Timeout(60)
class FixGatewayTest {
    @TempDir
    Path directory;

    private String database;
    private TestServer server;
    private Guest guest;

    @BeforeEach
    void start() throws Exception {
        database = Database.create();
        restart();
        guest = Guest.join(server.port);
    }

    private void restart() {
        server = TestServer.start(directory, database, "--exchange.fix.port=-1");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private FixClient connect() throws Exception {
        return new FixClient(server.bean(FixGateway.class).port());
    }

    private FixClient logon() throws Exception {
        FixClient client = connect();
        client.logon(guest.token(), 30);
        client.expect("A");
        return client;
    }

    @Test
    void anOrderIsAcceptedFilledAndCancelled() throws Exception {
        Guest other = Guest.join(server.port);
        try (FixClient client = logon()) {
            client.limit("buy-1", "NIMBLO", 1, 10, "140.00");
            var accepted = client.expect("8");
            assertEquals("0", accepted.get(150));
            assertEquals("buy-1", accepted.get(11));
            assertEquals("10", accepted.get(151));

            other.limit(UUID.randomUUID(), "NIMBLO", "SELL", 14_000, 4);
            var filled = client.expect("8");
            assertEquals("F", filled.get(150));
            assertEquals("1", filled.get(39));
            assertEquals("4", filled.get(32));
            assertEquals("140.00", filled.get(31));
            assertEquals("6", filled.get(151));
            assertEquals("140.0000", filled.get(6));

            client.cancel("stop-1", "buy-1", "NIMBLO", 1);
            var cancelled = client.expect("8");
            assertEquals("4", cancelled.get(150));
            assertEquals("stop-1", cancelled.get(11));
            assertEquals("buy-1", cancelled.get(41));
            assertEquals("4", cancelled.get(14));

            client.cancel("stop-2", "buy-1", "NIMBLO", 1);
            assertEquals("stop-2", client.expect("9").get(11));
        }
    }

    @Test
    void theAveragePriceCoversSeveralFills() throws Exception {
        Guest other = Guest.join(server.port);
        other.limit(UUID.randomUUID(), "NIMBLO", "SELL", 14_000, 1);
        other.limit(UUID.randomUUID(), "NIMBLO", "SELL", 14_010, 2);
        try (FixClient client = logon()) {
            client.limit("sweep", "NIMBLO", 1, 3, "141.00");
            assertEquals("0", client.expect("8").get(150));
            assertEquals("140.00", client.expect("8").get(31));
            var last = client.expect("8");
            assertEquals("2", last.get(39));
            assertEquals("140.0667", last.get(6));
        }
    }

    /** The point of the whole design: after a crash, sending an order again cannot run it twice. */
    @Test
    void anOrderSentAgainAfterARestartGetsItsOriginalAnswer() throws Exception {
        String token = guest.token();
        String order;
        try (FixClient client = logon()) {
            client.limit("once", "NIMBLO", 1, 5, "139.00");
            order = client.expect("8").get(37);
        }
        server.close();
        restart();
        try (FixClient client = connect()) {
            client.logon(token, 30);
            client.expect("A");
            var open = client.expect("8"); // every open order is reported at the logon
            assertEquals("I", open.get(150));
            assertEquals(order, open.get(37));

            client.limit("once", "NIMBLO", 1, 5, "139.00");
            var again = client.expect("8");
            assertEquals("I", again.get(150));
            assertEquals("Y", again.get(97));
            assertEquals(order, again.get(37));

            client.limit("once", "NIMBLO", 1, 6, "139.00");
            assertEquals("6", client.expect("8").get(103), "same ID, different order");
        }
    }

    @Test
    void refusalsSayWhy() throws Exception {
        try (FixClient client = logon()) {
            client.limit("a", "NOSUCH", 1, 1, "140.00");
            assertEquals("1", client.expect("8").get(103));
            client.limit("b", "NIMBLO", 1, 1, "0.01");
            assertTrue(client.expect("8").get(58).startsWith("The price must be between"));
            client.limit("c", "NIMBLO", 1, 1, "140.005"); // half a cent
            assertEquals("8", client.expect("8").get(39));
            client.limit("d", "NIMBLO", 2, 1_000, "140.00");
            assertTrue(client.expect("8").get(58).contains("Short selling"));
            client.send("D", "11=e", "54=1", "60=x", "38=1", "40=1");
            var reject = client.expect("3");
            assertEquals("55", reject.get(371));
            client.send("V", "262=x");
            assertEquals("V", client.expect("j").get(372));
        }
    }

    @Test
    void missedReportsAreSentAgain() throws Exception {
        try (FixClient client = logon()) {
            client.limit("one", "NIMBLO", 1, 1, "139.00");
            var first = client.expect("8");
            client.send("1", "112=ping");
            assertEquals("ping", client.expect("0").get(112));
            client.send("2", "7=1", "16=0");
            var gap = client.expect("4"); // the logon
            assertEquals("2", gap.get(36));
            var repeated = client.expect("8");
            assertEquals("Y", repeated.get(43));
            assertEquals(first.get(34), repeated.get(34));
            assertEquals(first.get(17), repeated.get(17));
            assertEquals("4", client.expect("4").get(36)); // the heartbeat
        }
    }

    @Test
    void aGapFromTheClientIsNoticedAndFilled() throws Exception {
        try (FixClient client = logon()) {
            client.skip(2);
            client.limit("late", "NIMBLO", 1, 1, "139.00");
            assertEquals("2", client.expect("2").get(7)); // asks for everything from 2
            client.sequence(2);
            client.send("4", "43=Y", "123=Y", "36=4");
            client.sequence(4);
            client.limit("late", "NIMBLO", 1, 1, "139.00");
            assertEquals("late", client.expect("8").get(11));
            client.sequence(2);
            client.send("0");
            assertTrue(client.expect("5").get(58).contains("too low"));
            assertNull(client.read());
        }
    }

    @Test
    void aDamagedMessageIsIgnoredAndLaterRequestedAgain() throws Exception {
        try (FixClient client = logon()) {
            client.sendDamaged("0");
            client.send("0");
            assertEquals("2", client.expect("2").get(7));
        }
    }

    @Test
    void aSilentClientIsAskedAndThenDropped() throws Exception {
        try (FixClient client = connect()) {
            client.logon(guest.token(), 1);
            client.expect("A");
            boolean asked = false;
            for (var message = client.read(); message != null; message = client.read()) {
                asked |= message.get(35).equals("1");
            }
            assertTrue(asked);
        }
    }

    @Test
    void nobodyGetsInWithoutASession() throws Exception {
        try (FixClient client = connect()) {
            client.logon("1.99999999999999.forged", 30);
            assertTrue(client.expect("5").get(58).startsWith("Password"));
            assertNull(client.read());
        }
        try (FixClient client = connect()) {
            client.raw("GET / HTTP/1.1\r\n\r\n");
            assertNull(client.read());
        }
    }

    @Test
    void anotherGuestsOrdersAreInvisibleAndUntouchable() throws Exception {
        Guest other = Guest.join(server.port);
        String theirs = other.limit(UUID.randomUUID(), "NIMBLO", "BUY", 13_900, 1).body().get("orderId").asString();
        try (FixClient client = logon()) {
            client.send("F", "11=x", "41=x", "37=" + theirs, "55=NIMBLO", "54=1", "60=x");
            assertEquals("x", client.expect("9").get(11));
            client.limit("mine", "NIMBLO", 1, 1, "139.00");
            assertNotEquals(theirs, client.expect("8").get(37));
        }
    }
}
