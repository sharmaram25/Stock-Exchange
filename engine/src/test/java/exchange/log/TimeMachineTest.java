package exchange.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.OrderType;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TimeMachineTest {
    private static final int COMMANDS = 10_000; // spans several checkpoints

    private final LogRecords records = new LogRecords();
    private final List<String> hashes = new ArrayList<>();
    private final List<List<Event>> events = new ArrayList<>();
    private final List<Long> ends = new ArrayList<>();
    private final Random random = new Random(5);

    /** Any order of visits must show exactly what the live engine held at that moment. */
    @Test
    void everyVisitMatchesTheLiveEngine() throws Exception {
        TimeMachine machine = new TimeMachine(log());
        long end = ends.getLast();
        for (int visit = 0; visit < 150; visit++) {
            int target = 1 + random.nextInt(COMMANDS);
            check(machine.at(target, end), target);
            check(machine.at(target, end), target);
            if (target > 1) {
                check(machine.at(target - 1, end), target - 1);
            }
            check(machine.at(target, end), target);
        }
        check(machine.at(4_096, end), 4_096);
        assertEquals(StateCodec.hash(new Engine()), StateCodec.hash(machine.at(0, end).engine()));
    }

    @Test
    void neverReadsPastTheDurableEnd() throws Exception {
        TimeMachine machine = new TimeMachine(log());
        check(machine.at(500, ends.get(500)), 500);
        assertThrows(IllegalArgumentException.class, () -> machine.at(501, ends.get(500)));
        check(machine.at(501, ends.get(501)), 501);

        assertThrows(IllegalArgumentException.class, () -> machine.at(700, ends.get(600)));
        check(machine.at(600, ends.get(600)), 600);
    }

    @Test
    void startsFromASnapshot() throws Exception {
        TimeMachine.Log log = log();
        Engine start = StateCodec.read(StateCodec.write(new TimeMachine(log).at(6_000, ends.getLast()).engine()));
        TimeMachine machine = new TimeMachine(log, new SnapshotStore.Snapshot(start, ends.get(6_000)));
        assertEquals(6_000, machine.earliest());
        check(machine.at(9_999, ends.getLast()), 9_999);
        check(machine.at(6_001, ends.getLast()), 6_001);
        assertThrows(IllegalArgumentException.class, () -> machine.at(5_999, ends.getLast()));
    }

    private void check(TimeMachine.Moment moment, int sequence) {
        assertEquals(sequence, moment.sequence());
        assertEquals(hashes.get(sequence), StateCodec.hash(moment.engine()));
        assertEquals(events.get(sequence), moment.events());
    }

    private TimeMachine.Log log() {
        Engine engine = new Engine();
        hashes.add(StateCodec.hash(engine));
        events.add(List.of());
        ends.add((long) LogFormat.FILE_HEADER);
        for (int sequence = 1; sequence <= COMMANDS; sequence++) {
            Command command = switch (sequence) {
                case 1 -> new Command.ListInstrument("NIMBLO", "Nimblo Robotics");
                case 2, 3 -> new Command.OpenAccount(AccountKind.BOT, "bot", 1_000_000_000, List.of(1_000_000L), 8);
                default -> new Command.PlaceOrder(
                        2 + random.nextInt(2), new UUID(sequence, 0), 0, random.nextBoolean() ? Side.BUY : Side.SELL,
                        OrderType.LIMIT, 95 + random.nextInt(11), 1 + random.nextInt(50));
            };
            records.append(sequence, sequence * 10L, command);
            List<Event> caused = new ArrayList<>();
            engine.apply(sequence, sequence * 10L, command, caused::add);
            events.add(caused);
            hashes.add(StateCodec.hash(engine));
            ends.add((long) LogFormat.FILE_HEADER + records.size());
        }
        ByteBuffer bytes = ByteBuffer.allocate(LogFormat.FILE_HEADER + records.size())
                .put(LogRecords.fileHeader()).put(records.bytes()).flip();
        return () -> (into, position) -> {
            if (position >= bytes.limit()) {
                return -1;
            }
            int count = (int) Math.min(into.remaining(), bytes.limit() - position);
            into.put(bytes.slice((int) position, count));
            return count;
        };
    }
}
