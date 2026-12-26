package exchange.server.replay;

import exchange.core.ExchangeCore;
import exchange.log.Position;
import exchange.log.SnapshotStore;
import exchange.log.TimeMachine;
import exchange.market.Market;
import exchange.market.Messages;
import exchange.market.Rewind;
import exchange.server.ApiException;
import exchange.server.session.RateLimiter;
import exchange.server.session.Sessions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shows the exchange just after any recent command, by replaying the log on the side. Never touches the
 * live engine. Only a recent stretch is offered, which bounds the work one request can cause.
 */
@RestController
class ReplayController {
    private static final long OFFERED = 50_000;
    private static final long MOVE_ON_AFTER = 3 * OFFERED;

    private final ExchangeCore core;
    private final Sessions sessions;
    private final RateLimiter limiter = new RateLimiter(40, 15, System::nanoTime);
    private TimeMachine machine;

    ReplayController(ExchangeCore core, Sessions sessions) {
        this.core = core;
        this.sessions = sessions;
    }

    /** @param instrument whose book to show if the command was not about one */
    @GetMapping("/api/moments/{sequence}")
    synchronized Messages.Moment moment(
            HttpServletRequest request, @PathVariable long sequence, @RequestParam(defaultValue = "0") int instrument)
            throws IOException {
        if (!limiter.allow(request.getRemoteAddr())) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Please slow down a little.");
        }
        if (instrument < 0 || instrument >= Market.LISTINGS.size()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Unknown instrument.");
        }
        Position end = core.durable();
        TimeMachine current = machine(end.sequence());
        long wanted = Math.clamp(sequence, current.earliest(), end.sequence());
        return Rewind.describe(current.at(wanted, end.offset()), instrument,
                sessions.accountId(request.getCookies()).orElse(-1), current.earliest(), end.sequence());
    }

    private TimeMachine machine(long latest) throws IOException {
        if (machine == null || latest - machine.earliest() > MOVE_ON_AFTER) {
            Optional<SnapshotStore.Snapshot> start = core.data().snapshots().latest(Math.max(0, latest - OFFERED));
            if (start.isEmpty() && latest > MOVE_ON_AFTER) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_SNAPSHOT",
                        "The past is not available until the next snapshot.");
            }
            if (machine != null) {
                machine.close();
            }
            TimeMachine.Log log = core.data()::openLog;
            machine = start.map(snapshot -> new TimeMachine(log, snapshot)).orElseGet(() -> new TimeMachine(log));
        }
        return machine;
    }
}
