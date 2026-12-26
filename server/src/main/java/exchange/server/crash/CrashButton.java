package exchange.server.crash;

import exchange.core.ExchangeCore;
import exchange.engine.StateCodec;
import exchange.server.ApiException;
import exchange.server.ExchangeSettings;
import exchange.server.live.Publisher;
import exchange.server.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.ByteBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kills the server process on request. {@link Runtime#halt} runs no shutdown hooks and flushes nothing, so
 * the only thing the next process has to go on is the command log.
 */
@RestController
public class CrashButton {
    private static final Logger log = LoggerFactory.getLogger(CrashButton.class);
    /** Long enough for browsers to receive the final state hash. In a cluster it only delays the takeover. */
    private static final long FAREWELL_MILLIS = 600;
    private static final long FAREWELL_MILLIS_IN_CLUSTER = 200;

    private final ExchangeCore core;
    private final Publisher publisher;
    private final Sessions sessions;
    private final ExchangeSettings.Crash settings;
    private final Path lastCrashFile;
    private volatile long availableAt;

    CrashButton(ExchangeCore core, Publisher publisher, Sessions sessions, ExchangeSettings settings)
            throws IOException {
        this.core = core;
        this.publisher = publisher;
        this.sessions = sessions;
        this.settings = settings.crash();
        this.lastCrashFile = settings.dataDirectory().resolve("last-crash");
        this.availableAt = Files.exists(lastCrashFile) && Files.size(lastCrashFile) == Long.BYTES
                ? ByteBuffer.wrap(Files.readAllBytes(lastCrashFile)).getLong() + this.settings.cooldown().toMillis()
                : 0;
    }

    public long availableAt() {
        return settings.enabled() ? availableAt : -1;
    }

    @PostMapping("/api/crash")
    @ResponseStatus(HttpStatus.ACCEPTED)
    synchronized void crash(HttpServletRequest request) throws IOException {
        sessions.require(request);
        long now = System.currentTimeMillis();
        if (!settings.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DISABLED", "The crash button is disabled on this server.");
        }
        if (core.cluster() != null && !core.cluster().canSpareThisMachine()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "COOLING_DOWN",
                    "Another machine is still down, and the exchange needs a majority. Try again in a moment.");
        }
        if (now < availableAt) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "COOLING_DOWN",
                    "The exchange was crashed recently. Try again in " + (availableAt - now + 999) / 1000 + " seconds.");
        }
        availableAt = now + settings.cooldown().toMillis();
        // On disk before crashing, or every restart would make the button available again.
        try (FileChannel file = FileChannel.open(
                lastCrashFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            file.write(ByteBuffer.allocate(Long.BYTES).putLong(now).flip());
            file.force(true);
        }
        core.query(engine -> {
            // This holds the engine's thread, so nothing can be added to the log after the hash is taken.
            String hash = StateCodec.hash(engine);
            log.info("Crashing on request at sequence {}, state {}", engine.lastSequence(), hash);
            publisher.announceCrash(engine.lastSequence(), hash);
            try {
                Thread.sleep(core.cluster() == null ? FAREWELL_MILLIS : FAREWELL_MILLIS_IN_CLUSTER);
            } catch (InterruptedException e) {
                // Crashing anyway.
            }
            Runtime.getRuntime().halt(137);
            return null;
        });
    }
}
