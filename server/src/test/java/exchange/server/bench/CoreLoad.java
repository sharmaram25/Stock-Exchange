package exchange.server.bench;

import exchange.core.ExchangeCore;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Queue, log with fsync, and engine, called directly from the generator's thread. */
final class CoreLoad {
    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory("exchange-core-load");
        var defaults = ExchangeCore.Config.defaults(directory);
        var config = new ExchangeCore.Config(
                directory, defaults.queueCapacity(), defaults.maxBatch(),
                Long.getLong("snapshotEvery", defaults.snapshotEvery()), defaults.minFreeBytes(), defaults.clock(),
                defaults.onFatal());
        try (ExchangeCore core = ExchangeCore.start(config, (s, t, e) -> {})) {
            core.submit(new ListInstrument("AAA", "A")).join();
            List<Long> accounts = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                accounts.add(core.submit(new OpenAccount(
                        AccountKind.BOT, "t", 1L << 50, List.of(1L << 40), 64)).join().sequence());
            }
            Workload workload = new Workload(accounts);
            run(core, workload, 20_000, 5); // warm-up, not reported
            System.out.println(OpenLoop.Outcome.HEADER);
            for (int rate : OpenLoop.rates(args, 1_000, 10_000, 50_000, 100_000, 200_000, 300_000, 400_000)) {
                System.out.println(run(core, workload, rate, 6));
            }
        }
    }

    private static OpenLoop.Outcome run(ExchangeCore core, Workload workload, int rate, int seconds) {
        return OpenLoop.run(rate, seconds, i -> {
            Command.Trader command = workload.next();
            return core.submit(command).thenApply(result -> {
                if (result.restingQuantity() > 0) {
                    workload.placed(command.account(), result.sequence());
                }
                return true;
            });
        });
    }
}
