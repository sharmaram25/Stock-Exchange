package exchange.server;

import exchange.core.ExchangeCore;
import exchange.log.DataDirectory;
import exchange.server.crash.CrashButton;
import exchange.server.history.Projector;
import exchange.server.live.Publisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SystemController {
    /**
     * @param standby          null when replication is off, otherwise ALONE, CATCHING_UP or IN_SYNC
     * @param crashAvailableAt epoch milliseconds, or -1 if the crash button is disabled
     */
    record Status(
            String processId,
            DataDirectory.Report recovery,
            long sequence,
            long projectedSequence,
            int queued,
            int viewers,
            String standby,
            long crashAvailableAt) {}

    private final ExchangeCore core;
    private final Projector projector;
    private final Publisher publisher;
    private final CrashButton crash;

    SystemController(ExchangeCore core, Projector projector, Publisher publisher, CrashButton crash) {
        this.core = core;
        this.projector = projector;
        this.publisher = publisher;
        this.crash = crash;
    }

    @GetMapping("/api/system")
    Status status() {
        return new Status(
                publisher.processId(), core.recovery(), core.durable().sequence(), projector.projectedSequence(),
                core.queued(), publisher.viewers(),
                core.replicator() == null ? null : core.replicator().state().name(), crash.availableAt());
    }
}
