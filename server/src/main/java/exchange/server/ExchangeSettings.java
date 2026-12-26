package exchange.server;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param secureCookie send the session cookie over HTTPS only; turn on whenever the site has HTTPS
 * @param sessionKey   signs session cookies; if empty, a random one is kept in the data directory. The machines
 *                     of a cluster must share one, or guests would be strangers to a new leader
 */
@ConfigurationProperties("exchange")
public record ExchangeSettings(
        Path dataDirectory,
        boolean botsEnabled,
        boolean secureCookie,
        String sessionKey,
        int queueCapacity,
        long snapshotEvery,
        Guest guest,
        Crash crash,
        Cluster cluster,
        Fix fix) {

    /**
     * @param cash        starting cash in ticks (cents)
     * @param shares      starting shares of every instrument
     * @param maxCommands orders and cancels one guest may send in total
     */
    public record Guest(
            Duration lifetime,
            long cash,
            long shares,
            int maxCommands,
            int maxActive,
            int joinsPerMinute,
            int ordersPerSecond) {}

    public record Crash(boolean enabled, Duration cooldown) {}

    /**
     * @param self           this machine's number, or 0 to run alone
     * @param machines       all machines as {@code 1=host:port,2=host:port,3=host:port}, the same everywhere
     * @param electionMillis how long the leader may be silent before the others replace it
     */
    public record Cluster(int self, String machines, int electionMillis) {
        Map<Integer, String> addresses() {
            Map<Integer, String> addresses = new TreeMap<>();
            for (String machine : machines.split(",")) {
                String[] parts = machine.strip().split("=", 2);
                addresses.put(Integer.parseInt(parts[0]), parts[1]);
            }
            return addresses;
        }
    }

    /** @param port for the FIX gateway; 0 for none, -1 to pick a free one */
    public record Fix(int port, int maxSessions) {}
}
