package exchange.server;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Writes and reads FIX by hand, so that the gateway is not tested with its own code. */
final class FixClient implements AutoCloseable {
    private final Socket socket;
    private final BufferedInputStream in;
    private int next = 1;

    FixClient(int port) throws IOException {
        socket = new Socket("localhost", port);
        socket.setSoTimeout(10_000);
        in = new BufferedInputStream(socket.getInputStream());
    }

    void logon(String password, int heartbeat) throws IOException {
        send("A", "98=0", "108=" + heartbeat, "141=Y", "553=guest", "554=" + password);
    }

    void limit(String id, String symbol, int side, long quantity, String price) throws IOException {
        send("D", "11=" + id, "55=" + symbol, "54=" + side, "60=20260101-00:00:00", "38=" + quantity, "40=2",
                "44=" + price);
    }

    void cancel(String id, String original, String symbol, int side) throws IOException {
        send("F", "11=" + id, "41=" + original, "55=" + symbol, "54=" + side, "60=20260101-00:00:00");
    }

    void send(String type, String... fields) throws IOException {
        raw(encode(type, fields));
    }

    void sendDamaged(String type) throws IOException {
        raw(encode(type).replace("56=REPLAY", "56=REPLAX"));
    }

    void skip(int messages) {
        next += messages;
    }

    void sequence(int number) {
        next = number;
    }

    private String encode(String type, String... fields) {
        String body = "35=" + type + "|49=TESTER|56=REPLAY|34=" + next++ + "|52=20260101-00:00:00.000|"
                + (fields.length == 0 ? "" : String.join("|", fields) + "|");
        body = body.replace('|', '\1');
        String message = "8=FIX.4.4\0019=" + body.length() + "\1" + body;
        int sum = message.chars().sum() % 256;
        return message + "10=%03d\1".formatted(sum);
    }

    void raw(String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    /** The fields of the next message by tag, or null when the gateway has hung up. */
    Map<Integer, String> read() throws IOException {
        Map<Integer, String> fields = new HashMap<>();
        StringBuilder text = new StringBuilder();
        int sum = 0;
        int fieldSum = 0;
        int bodyStart = 0;
        int length = 0;
        try {
            for (int b; (b = in.read()) >= 0; ) {
                fieldSum += b;
                length++;
                if (b != 1) {
                    text.append((char) b);
                    continue;
                }
                String[] field = text.toString().split("=", 2);
                fields.put(Integer.parseInt(field[0]), field[1]);
                if (field[0].equals("10")) {
                    if (Integer.parseInt(field[1]) != sum % 256) {
                        throw new AssertionError("Wrong checksum in " + fields);
                    }
                    if (Integer.parseInt(fields.get(9)) != length - bodyStart - 7) {
                        throw new AssertionError("Wrong length in " + fields);
                    }
                    return fields;
                }
                if (field[0].equals("9")) {
                    bodyStart = length;
                }
                sum += fieldSum;
                fieldSum = 0;
                text.setLength(0);
            }
        } catch (SocketException e) {
            // Closed while this side was still sending.
        }
        return null;
    }

    /** The next message, which must have this type. */
    Map<Integer, String> expect(String type) throws IOException {
        Map<Integer, String> message = read();
        if (message == null || !type.equals(message.get(35))) {
            throw new AssertionError("Expected a message of type " + type + " but got " + message);
        }
        return message;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
