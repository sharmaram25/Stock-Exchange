package exchange.server;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param secureCookie send the session cookie over HTTPS only; turn on whenever the site has HTTPS
 * @param sessionKey   signs session cookies; if empty, a random one is kept in the data directory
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
        Replica replica,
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
     * @param port     where a standby may connect, 0 for no replication; for a private network only
     * @param required answer nothing that a standby has not confirmed, and so stop when there is none
     */
    public record Replica(int port, boolean required) {}

    /** @param port for the FIX gateway; 0 for none, -1 to pick a free one */
    public record Fix(int port, int maxSessions) {}
}
