package exchange.server;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param secureCookie send the session cookie over HTTPS only; turn on whenever the site has HTTPS */
@ConfigurationProperties("exchange")
public record ExchangeSettings(
        Path dataDirectory,
        boolean botsEnabled,
        boolean secureCookie,
        int queueCapacity,
        long snapshotEvery,
        Guest guest,
        Crash crash) {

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
}
