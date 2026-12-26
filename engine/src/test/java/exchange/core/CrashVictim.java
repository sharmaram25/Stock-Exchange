package exchange.core;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import exchange.engine.OrderType;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.View;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Runs an exchange under load until it is killed. Prints one line for every acknowledged command, after
 * the acknowledgement, so whatever the parent process reads was promised to a client.
 */
public final class CrashVictim {
    private static final int TRADERS = 4;
    private static final int IN_FLIGHT = 16;

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[1]);
        var defaults = ExchangeCore.Config.defaults(Path.of(args[0]));
        // Frequent snapshots, so that many kills land while one is being written.
        var config = new ExchangeCore.Config(
                defaults.directory(), defaults.queueCapacity(), 64, 300, 0, defaults.clock(), defaults.onFatal());
        ExchangeCore core = ExchangeCore.start(config, (sequence, time, events) -> {},
                args.length > 2 ? new ExchangeCore.ReplicaSettings(Integer.parseInt(args[2]), true) : null,
                (commands, syncNanos, confirmNanos) -> {});

        if (core.query(engine -> engine.instruments().isEmpty()).get()) {
            core.submit(new ListInstrument("ACME", "Acme")).get();
        }
        while (core.query(engine -> engine.accounts().size()).get() < TRADERS) {
            core.submit(new OpenAccount(AccountKind.BOT, "t", 1_000_000_000, List.of(1_000_000L), 1_000_000)).get();
        }
        List<Long> accounts = core.query(e -> e.accounts().stream().map(View.Account::id).toList()).get();
        for (int i = 0; i < TRADERS; i++) {
            Random random = new Random(seed + i);
            long account = accounts.get(i);
            Thread.ofPlatform().start(() -> trade(core, account, random));
        }
    }

    private static void trade(ExchangeCore core, long account, Random random) {
        PrintStream out = System.out;
        long lastOrder = 0;
        while (true) {
            Command[] commands = new Command[IN_FLIGHT];
            CompletableFuture<?>[] answers = new CompletableFuture<?>[IN_FLIGHT];
            for (int i = 0; i < IN_FLIGHT; i++) {
                UUID key = new UUID(random.nextLong(), random.nextLong());
                commands[i] = random.nextInt(4) == 0
                        ? new CancelOrder(account, key, lastOrder)
                        : new PlaceOrder(
                                account, key, 0, random.nextBoolean() ? Side.BUY : Side.SELL, OrderType.LIMIT,
                                95 + random.nextInt(11), 1 + random.nextInt(20));
                answers[i] = core.submit(commands[i]);
            }
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < IN_FLIGHT; i++) {
                Result result = (Result) answers[i].join();
                lastOrder = result.sequence();
                lines.append(describe(commands[i], result)).append('\n');
            }
            synchronized (out) {
                out.print(lines);
                out.flush();
            }
        }
    }

    /** Fully describes a command and its answer on one line. */
    public static String describe(Command command, Result result) {
        return "ack " + command + " => " + result;
    }

    /** Returns the acknowledgements read from the process before it died. */
    public static List<String> runAndKill(Path directory, Random random, String... more) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xshare:auto",
                "-cp", System.getProperty("java.class.path"),
                CrashVictim.class.getName(), directory.toString(), Long.toString(random.nextLong())));
        command.addAll(List.of(more));
        Process process = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        List<String> acknowledged = new ArrayList<>();
        Thread reader = Thread.ofPlatform().start(() -> {
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    acknowledged.add(line);
                }
            } catch (IOException e) {
                // The pipe breaks when the process dies.
            }
        });
        // Long enough to usually be trading, short enough to sometimes hit startup and recovery.
        if (process.waitFor(150 + random.nextInt(900), TimeUnit.MILLISECONDS)) {
            throw new AssertionError("exited by itself");
        }
        process.destroyForcibly().waitFor();
        reader.join();
        if (!acknowledged.isEmpty() && !acknowledged.getLast().endsWith("]")) {
            acknowledged.removeLast(); // the kill cut this line short
        }
        return acknowledged;
    }
}
