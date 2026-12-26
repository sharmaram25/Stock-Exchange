package exchange.server.bench;

import exchange.core.ExchangeCore;
import exchange.engine.AccountKind;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.log.DataDirectory;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Recovers logs of growing size, each time in a new JVM, with and without a snapshot near the end. */
final class RecoveryTime {
    private static final int RUNS = 3;

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            probe(Path.of(args[0]));
            return;
        }
        System.out.println("| Commands | Log MB | Full replay ms | With snapshot ms | Replayed after snapshot |");
        System.out.println("|---:|---:|---:|---:|---:|");
        for (int commands : List.of(10_000, 100_000, 1_000_000, 3_000_000)) {
            Path directory = Files.createTempDirectory("exchange-recovery");
            // One snapshot, a tenth of the way before the end.
            write(directory, commands, commands * 9L / 10);
            String[] withSnapshot = median(directory);
            try (var files = Files.list(directory)) {
                for (Path file : files.filter(f -> f.getFileName().toString().startsWith("snapshot-")).toList()) {
                    Files.delete(file);
                }
            }
            String[] full = median(directory);
            System.out.printf("| %,d | %.1f | %s | %s | %,d |%n",
                    commands, Long.parseLong(full[2]) / 1e6, full[0], withSnapshot[0], Long.parseLong(withSnapshot[1]));
        }
    }

    private static void write(Path directory, int commands, long snapshotEvery) throws Exception {
        var defaults = ExchangeCore.Config.defaults(directory);
        var config = new ExchangeCore.Config(directory, defaults.queueCapacity(), defaults.maxBatch(), snapshotEvery,
                0, defaults.clock(), defaults.onFatal());
        try (ExchangeCore core = ExchangeCore.start(config, (s, t, e) -> {})) {
            core.submit(new ListInstrument("AAA", "A")).join();
            List<Long> accounts = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                accounts.add(core.submit(new OpenAccount(
                        AccountKind.BOT, "t", 1L << 50, List.of(1L << 40), 64)).join().sequence());
            }
            Workload workload = new Workload(accounts);
            List<CompletableFuture<?>> pending = new ArrayList<>();
            for (int i = 201; i < commands; i++) {
                var command = workload.next();
                pending.add(core.submit(command).thenAccept(result -> {
                    if (result.restingQuantity() > 0) {
                        workload.placed(command.account(), result.sequence());
                    }
                }));
                if (pending.size() == 4_000) {
                    pending.forEach(CompletableFuture::join);
                    pending.clear();
                }
            }
            pending.forEach(CompletableFuture::join);
            while (core.data().snapshots().latest(Long.MAX_VALUE).isEmpty()) {
                Thread.sleep(50); // written in the background, and abandoned if we close first
            }
        }
    }

    private static String[] median(Path directory) throws Exception {
        List<String[]> results = new ArrayList<>();
        for (int i = 0; i < RUNS; i++) {
            Process process = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-cp", System.getProperty("java.class.path"), RecoveryTime.class.getName(),
                            directory.toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (var out = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                results.add(out.readLine().split(" "));
            }
            process.waitFor();
        }
        results.sort(java.util.Comparator.comparingLong(r -> Long.parseLong(r[0])));
        return results.get(RUNS / 2);
    }

    private static void probe(Path directory) throws Exception {
        try (DataDirectory data = DataDirectory.open(directory)) {
            var recovered = data.recover();
            recovered.log().close();
            var report = recovered.report();
            System.out.println(Math.round(report.millis()) + " " + report.replayed() + " " + report.logBytes());
        }
    }
}
