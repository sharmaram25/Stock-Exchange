package exchange.server.fix;

import exchange.core.ExchangeCore;
import exchange.engine.Event;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.Socket;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * One client's connection: logon, sequence numbers, heartbeats and resending. What orders mean is up to
 * {@link OrderEntry}.
 *
 * <p>A session starts at sequence number 1 on every logon and is not stored. Nothing is lost by that: after
 * a disconnect or a crash the client sends its unanswered orders again with the same ClOrdID, and the
 * engine, which remembers those through crashes, returns the original answer.
 */
final class FixSession {
    static final String COMP_ID = "REPLAY";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final int LOGON_MILLIS = 10_000;
    private static final int INBOX = 10_000;
    private static final int REMEMBERED = 10_000;

    private sealed interface Item {}

    private record Received(FixMessage message) implements Item {}

    private record Happened(long sequence, long timestamp, List<Event> events) implements Item {}

    private record Ended() implements Item {}

    private record Sent(FixMessage message, String time) {}

    private final Socket socket;
    private final ExchangeCore core;
    private final FixFeed feed;
    private final OrderEntry orders;
    private final Function<String, OptionalLong> authenticate;
    private final ArrayBlockingQueue<Item> inbox = new ArrayBlockingQueue<>(INBOX);
    /** Reports by sequence number, for clients that missed some. Session messages are never sent twice. */
    private final TreeMap<Integer, Sent> sent = new TreeMap<>();

    private String client;
    private int nextIn = 1;
    private int nextOut = 1;
    private int resendRequestedFor;
    private long heartbeatNanos;
    private long lastIn = System.nanoTime();
    private long lastOut = lastIn;
    private boolean testRequested;
    private volatile boolean open = true;

    FixSession(Socket socket, ExchangeCore core, FixFeed feed, OrderEntry orders,
            Function<String, OptionalLong> authenticate) {
        this.socket = socket;
        this.core = core;
        this.feed = feed;
        this.orders = orders;
        this.authenticate = authenticate;
    }

    /** Called by the writer thread. A client too slow to keep up is disconnected; it can log on again. */
    void offer(long sequence, long timestamp, List<Event> events) {
        if (open && !inbox.offer(new Happened(sequence, timestamp, events))) {
            open = false;
            Thread.startVirtualThread(this::disconnect);
        }
    }

    void disconnect() {
        open = false;
        try {
            socket.close();
        } catch (IOException e) {
            // Gone either way.
        }
    }

    void run() {
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(LOGON_MILLIS);
            var in = new BufferedInputStream(socket.getInputStream());
            if (!logon(FixMessage.read(in))) {
                return;
            }
            socket.setSoTimeout(0); // from here on, heartbeats notice a dead client
            Thread.ofVirtual().name("fix-read").start(() -> read(in));
            converse();
        } catch (IOException e) {
            // The client went away or sent something that is not FIX.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            open = false;
            feed.sessions().remove(this);
        }
    }

    private boolean logon(FixMessage message) throws IOException {
        if (message == null || !message.is(35, "A") || message.get(49) == null) {
            return false; // the standard says to hang up without a word
        }
        client = message.get(49);
        String problem = null;
        OptionalLong account = OptionalLong.empty();
        int seconds = number(message.get(108));
        if (!core.leads()) {
            problem = "Another machine leads the exchange. Connect to that one";
        } else if (!message.is(56, COMP_ID)) {
            problem = "TargetCompID must be " + COMP_ID;
        } else if (!message.is(141, "Y") || !message.is(34, "1")) {
            problem = "Every session starts at 1. Log on with ResetSeqNumFlag=Y and MsgSeqNum=1";
        } else if (seconds < 1 || seconds > 300) {
            problem = "HeartBtInt must be between 1 and 300 seconds";
        } else if (message.get(554) == null || (account = authenticate.apply(message.get(554))).isEmpty()) {
            problem = "Password must be the token of a current guest session";
        }
        if (problem != null) {
            send(FixMessage.of("5").with(58, problem));
            return false;
        }
        nextIn = 2;
        heartbeatNanos = TimeUnit.SECONDS.toNanos(seconds);
        // Listen first and look second, so that nothing falls in between.
        feed.sessions().add(this);
        if (!orders.begin(account.getAsLong())) {
            send(FixMessage.of("5").with(58, "This guest session has ended"));
            return false;
        }
        send(FixMessage.of("A").with(98, 0).with(108, seconds).with(141, "Y"));
        sendAll(orders.openOrders());
        return true;
    }

    private void read(BufferedInputStream in) {
        try {
            for (FixMessage message; (message = FixMessage.read(in)) != null; ) {
                inbox.put(new Received(message)); // waits when full, which in turn makes the client wait
            }
        } catch (IOException e) {
            // Same as the end.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        disconnect();
        inbox.offer(new Ended());
    }

    /** Everything after the logon happens on this one thread, in the order it arrived. */
    private void converse() throws IOException, InterruptedException {
        while (open) {
            switch (inbox.poll(200, TimeUnit.MILLISECONDS)) {
                case Received(FixMessage message) -> {
                    lastIn = System.nanoTime();
                    testRequested = false;
                    if (!receive(message)) {
                        return;
                    }
                }
                case Happened(long sequence, long timestamp, List<Event> events) ->
                        sendAll(orders.reports(sequence, timestamp, events));
                case Ended() -> {
                    return;
                }
                case null -> {}
            }
            if (!core.leads()) {
                logout("This machine no longer leads the exchange. Connect to the one that does");
                return;
            }
            long now = System.nanoTime();
            if (now - lastOut >= heartbeatNanos) {
                send(FixMessage.of("0"));
            }
            if (now - lastIn > heartbeatNanos * 5 / 2) {
                return;
            }
            if (now - lastIn > heartbeatNanos * 3 / 2 && !testRequested) {
                testRequested = true;
                send(FixMessage.of("1").with(112, "are you there"));
            }
        }
    }

    /** Returns false when the session is over. */
    private boolean receive(FixMessage message) throws IOException {
        int sequence = number(message.get(34));
        if (sequence < 1 || !message.is(49, client) || !message.is(56, COMP_ID)) {
            return logout("Every message needs MsgSeqNum and the CompIDs of the logon");
        }
        if (message.is(35, "4") && !message.is(123, "Y")) {
            return reset(message, sequence); // the one message whose own number does not matter
        }
        if (sequence > nextIn) {
            if (message.is(35, "2")) {
                resend(message); // or two sides that each miss something would wait for each other
            }
            if (message.is(35, "5")) {
                return logout("Goodbye");
            }
            if (resendRequestedFor != nextIn) {
                resendRequestedFor = nextIn;
                send(FixMessage.of("2").with(7, nextIn).with(16, 0));
            }
            return true; // it will come again, in order
        }
        if (sequence < nextIn) {
            return message.is(43, "Y") || logout("MsgSeqNum too low, expected " + nextIn + " but got " + sequence);
        }
        nextIn++;
        switch (message.type()) {
            case "0", "3" -> {}
            case "1" -> send(FixMessage.of("0").with(112, message.get(112) == null ? "" : message.get(112)));
            case "2" -> resend(message);
            case "4" -> {
                return reset(message, sequence);
            }
            case "5" -> {
                return logout("Goodbye");
            }
            case "A" -> {
                return logout("Already logged on");
            }
            default -> sendAll(orders.receive(message, sequence));
        }
        return true;
    }

    private boolean reset(FixMessage message, int sequence) throws IOException {
        int next = number(message.get(36));
        if (next < nextIn) {
            send(reject(sequence, 36, 5, "NewSeqNo must be at least " + nextIn));
        } else {
            nextIn = next;
        }
        return true;
    }

    /** Repeats the reports in the range and replaces everything between them with one gap fill each. */
    private void resend(FixMessage request) throws IOException {
        int from = number(request.get(7));
        int to = number(request.get(16)) == 0 ? nextOut - 1 : Math.min(number(request.get(16)), nextOut - 1);
        if (from < 1) {
            send(reject(number(request.get(34)), 7, 5, "BeginSeqNo must be at least 1"));
            return;
        }
        if (nextOut - from > REMEMBERED) {
            logout("That is too long ago. Log on again to see your open orders");
            disconnect();
            return;
        }
        int next = from;
        for (var entry : sent.subMap(from, true, Math.max(from, to), true).entrySet()) {
            fillGap(next, entry.getKey());
            write(entry.getValue().message(), entry.getKey(), entry.getValue().time());
            next = entry.getKey() + 1;
        }
        fillGap(next, to + 1);
    }

    private void fillGap(int from, int next) throws IOException {
        if (from < next) {
            write(FixMessage.of("4").with(123, "Y").with(36, next), from, TIME.format(Instant.now()));
        }
    }

    private boolean logout(String text) throws IOException {
        send(FixMessage.of("5").with(58, text));
        return false;
    }

    private void sendAll(List<FixMessage> messages) throws IOException {
        for (FixMessage message : messages) {
            sent.put(nextOut, new Sent(message, TIME.format(Instant.now())));
            if (sent.size() > REMEMBERED) {
                sent.pollFirstEntry();
            }
            send(message);
        }
    }

    private void send(FixMessage message) throws IOException {
        write(message, nextOut++, null);
    }

    /** @param firstSent when this repeats an earlier message, the time that one was sent */
    private void write(FixMessage message, int sequence, String firstSent) throws IOException {
        FixMessage whole = FixMessage.of(message.type()).with(49, COMP_ID).with(56, client).with(34, sequence);
        if (firstSent != null) {
            whole.with(43, "Y").with(122, firstSent);
        }
        whole.with(52, TIME.format(Instant.now())).withAll(message);
        socket.getOutputStream().write(whole.encode());
        lastOut = System.nanoTime();
    }

    static FixMessage reject(int sequence, int tag, int reason, String text) {
        return FixMessage.of("3").with(45, sequence).with(371, tag).with(373, reason).with(58, text);
    }

    static String time(long epochMillis) {
        return TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    /** -1 if it is missing or not a whole number. */
    static int number(String text) {
        try {
            return text == null ? -1 : Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
