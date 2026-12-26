package exchange.engine;

import exchange.engine.Command.CancelOrder;
import exchange.engine.Command.ListInstrument;
import exchange.engine.Command.OpenAccount;
import exchange.engine.Command.PlaceOrder;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/**
 * The engine alone on one thread: no log, no queue, no network. Each operation is one command from a mix of
 * half limit orders near the middle, 40% cancels of recent orders and 10% market orders.
 */
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class EngineBenchmark {
    private static final int TRADERS = 200;
    private static final int RECENT = 4_096;

    private Engine engine;
    private SplittableRandom random;
    private final long[] orders = new long[RECENT];
    private final long[] owners = new long[RECENT];
    private int next;

    @Setup(Level.Iteration)
    public void setUp() {
        engine = new Engine();
        random = new SplittableRandom(42);
        next = 0;
        apply(new ListInstrument("AAA", "A"));
        for (int i = 0; i < TRADERS; i++) {
            apply(new OpenAccount(AccountKind.BOT, "t", 1L << 50, List.of(1L << 40), 64));
        }
        for (int i = 0; i < 20_000; i++) {
            apply(command());
        }
    }

    @Benchmark
    @BenchmarkMode({Mode.Throughput, Mode.SampleTime})
    public Result mixedCommands(Blackhole events) {
        return engine.apply(engine.lastSequence() + 1, 0, command(), events::consume);
    }

    /** The cost of making the commands, to be subtracted when reading the result above. */
    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    public Command commandCreationOnly() {
        return command();
    }

    private Command command() {
        long account = 2 + random.nextInt(TRADERS);
        UUID key = new UUID(random.nextLong(), random.nextLong());
        int choice = random.nextInt(10);
        if (choice < 4) {
            int recent = random.nextInt(RECENT);
            return new CancelOrder(owners[recent] == 0 ? account : owners[recent], key, orders[recent]);
        }
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long quantity = 1 + random.nextInt(100);
        if (choice == 4) {
            return new PlaceOrder(account, key, 0, side, OrderType.MARKET, 0, quantity);
        }
        int slot = next++ % RECENT;
        orders[slot] = engine.lastSequence() + 1;
        owners[slot] = account;
        long away = random.nextInt(50) - 5;
        return new PlaceOrder(
                account, key, 0, side, OrderType.LIMIT, side == Side.BUY ? 10_000 - away : 10_000 + away, quantity);
    }

    private void apply(Command command) {
        engine.apply(engine.lastSequence() + 1, 0, command, event -> {});
    }
}
