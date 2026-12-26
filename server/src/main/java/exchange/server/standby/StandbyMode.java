package exchange.server.standby;

import exchange.replica.Standby;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.PropertySource;

/**
 * Runs this process as a copy of another exchange (STANDBY_OF=host:port) until someone creates a file
 * called {@code promote} in its data directory. Nothing promotes it automatically: two machines cannot
 * tell a dead partner from a broken cable, and guessing wrong would leave two exchanges trading.
 */
public final class StandbyMode {
    static final String PROMOTE = "promote";
    /** Marks a former standby, so that it stays an exchange when it restarts. */
    static final String PROMOTED = "promoted";
    /** Written into the promote file, accepts that answered orders may be missing. */
    static final String FORCE = "force";
    private static final Logger log = LoggerFactory.getLogger(StandbyMode.class);

    private StandbyMode() {}

    public static void runUntilPromoted(PropertySource<?> arguments) throws IOException {
        String primary = setting(arguments, "exchange.standby-of", "STANDBY_OF", "");
        Path directory = Path.of(setting(arguments, "exchange.data-directory", "DATA_DIRECTORY", "data"));
        if (primary.isBlank() || Files.exists(directory.resolve(PROMOTED))) {
            return;
        }
        int colon = primary.lastIndexOf(':');
        String host = primary.substring(0, colon);
        int port = Integer.parseInt(primary.substring(colon + 1));

        try (Standby standby = new Standby(directory)) {
            log.info("Standing by for {} from sequence {}. To take over, create {}",
                    primary, standby.sequence(), directory.resolve(PROMOTE));
            standby.follow(() -> new InetSocketAddress(host, port), silence -> promoted(directory, standby, silence));
            log.info("Promoted at sequence {}", standby.sequence());
        }
        Files.move(directory.resolve(PROMOTE), directory.resolve(PROMOTED), StandardCopyOption.ATOMIC_MOVE);
    }

    private static boolean promoted(Path directory, Standby standby, long silence) {
        Path request = directory.resolve(PROMOTE);
        try {
            if (!Files.exists(request)) {
                return false;
            }
            if (standby.complete() || Files.readString(request).strip().equals(FORCE)) {
                return true;
            }
            Files.delete(request);
            log.error("Not promoted: this copy was not complete when the primary was last heard, {} ms ago. Answered"
                    + " orders may be missing. To accept that, write the word {} into {}", silence, FORCE, request);
        } catch (IOException e) {
            log.warn("Could not read {}, will look again: {}", request, e.getMessage());
        }
        return false;
    }

    private static String setting(PropertySource<?> arguments, String name, String variable, String otherwise) {
        return Optional.ofNullable(arguments.getProperty(name)).map(Object::toString)
                .or(() -> Optional.ofNullable(System.getenv(variable))).orElse(otherwise);
    }
}
