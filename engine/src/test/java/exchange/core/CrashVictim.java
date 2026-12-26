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
import exchange.engine.StateCodec;
import exchange.engine.View;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * Runs an exchange, or one machine of a cluster, under load until it is killed. Prints one line for every
 * acknowledged command, after the acknowledgement, so whatever the parent process reads was promised to a
 * client.
 *
 * <p>Arguments: directory, seed (0 for no load, only printing the state), and for a cluster this machine's
 * number and the ports of all machines.
 */
public final class CrashVictim {
    static final String ACK = "ack ";
    static final String STATE = "state ";
    static final int ELECTION_MILLIS = 300;

    private static final int TRADERS = 4;
    private static final int IN_FLIGHT = 16;

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[1]);
        var defaults = ExchangeCore.Config.defaults(Path.of(args[0]));
        // Frequent snapshots, so that many kills land while one is being written.
        var config = new ExchangeCore.Config(
                defaults.directory(), defaults.queueCapacity(), 64, 300, 0, defaults.clock(), defaults.onFatal());
        ExchangeCore.Cluster cluster = args.length == 2 ? null : cluster(args);
        ExchangeCore core = ExchangeCore.start(config, (sequence, time, events) -> {}, cluster, BatchMeter.NONE);
        if (seed == 0) {
            printState(core);
        }
        for (Random random = new Random(seed); ; Thread.sleep(2)) {
            if (core.leads()) {
                try {
                    trade(core, random);
                } catch (ExecutionException | ExchangeUnavailableException e) {
                    if (cluster == null) {
                        throw e;
                    } // else no longer the leader
                }
            }
        }
    }

    private static ExchangeCore.Cluster cluster(String[] args) {
        int self = Integer.parseInt(args[2]);
        Map<Integer, Supplier<InetSocketAddress>> others = new HashMap<>();
        for (int id = 1; id <= args.length - 3; id++) {
            if (id != self) {
                var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(args[2 + id]));
                others.put(id, () -> address);
            }
        }
        return new ExchangeCore.Cluster(self, Integer.parseInt(args[2 + self]), others, ELECTION_MILLIS);
    }

    private static void printState(ExchangeCore core) throws Exception {
        for (String printed = ""; ; Thread.sleep(50)) {
            String state = core.query(engine -> STATE + engine.lastSequence() + " " + StateCodec.hash(engine)).get();
            if (!state.equals(printed)) {
                System.out.println(state);
                printed = state;
            }
        }
    }

    /** Returns when this machine stops being the leader. */
    private static void trade(ExchangeCore core, Random random) throws ExecutionException, InterruptedException {
        if (core.query(engine -> engine.instruments().isEmpty()).get()) {
            core.submit(new ListInstrument("ACME", "Acme")).get();
        }
        while (core.query(engine -> engine.accounts().size()).get() < TRADERS) {
            core.submit(new OpenAccount(AccountKind.BOT, "t", 1_000_000_000, List.of(1_000_000L), 1_000_000)).get();
        }
        List<Long> accounts = core.query(e -> e.accounts().stream().map(View.Account::id).toList()).get();
        List<Thread> traders = new ArrayList<>();
        for (int i = 0; i < TRADERS; i++) {
            Random own = new Random(random.nextLong());
            long account = accounts.get(i);
            traders.add(Thread.ofPlatform().start(() -> trade(core, account, own)));
        }
        for (Thread trader : traders) {
            trader.join();
        }
    }

    private static void trade(ExchangeCore core, long account, Random random) {
        PrintStream out = System.out;
        long lastOrder = 0;
        for (boolean leading = true; leading; ) {
            List<Command> commands = new ArrayList<>();
            List<CompletableFuture<Result>> answers = new ArrayList<>();
            try {
                for (int i = 0; i < IN_FLIGHT; i++) {
                    UUID key = new UUID(random.nextLong(), random.nextLong());
                    Command command = random.nextInt(4) == 0
                            ? new CancelOrder(account, key, lastOrder)
                            : new PlaceOrder(
                                    account, key, 0, random.nextBoolean() ? Side.BUY : Side.SELL, OrderType.LIMIT,
                                    95 + random.nextInt(11), 1 + random.nextInt(20));
                    answers.add(core.submit(command));
                    commands.add(command);
                }
            } catch (ExchangeUnavailableException e) {
                leading = false;
            }
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < answers.size(); i++) {
                try {
                    Result result = answers.get(i).join();
                    lastOrder = result.sequence();
                    lines.append(describe(commands.get(i), result)).append('\n');
                } catch (CompletionException e) {
                    leading = false; // the outcome is unknown, so nothing was promised
                }
            }
            synchronized (out) {
                out.print(lines);
                out.flush();
            }
        }
    }

    /** Fully describes a command and its answer on one line. */
    static String describe(Command command, Result result) {
        return ACK + command + " => " + result;
    }
}
