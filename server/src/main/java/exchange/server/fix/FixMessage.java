package exchange.server.fix;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** One FIX 4.4 message: a list of {@code tag=value} fields, each ended by the byte 1. */
final class FixMessage {
    static final String VERSION = "FIX.4.4";
    private static final char END = 1;
    private static final int LARGEST_BODY = 4_096;

    /** The bytes are not FIX, so it is impossible to say where the next message starts. */
    static final class FramingException extends IOException {
        private static final long serialVersionUID = 1;

        FramingException(String problem) {
            super(problem);
        }
    }

    private record Field(int tag, String value) {}

    private final List<Field> fields = new ArrayList<>();

    static FixMessage of(String type) {
        return new FixMessage().with(35, type);
    }

    FixMessage with(int tag, Object value) {
        String text = value.toString();
        // A value that came from outside must not be able to add fields of its own.
        fields.add(new Field(tag, text.indexOf(END) < 0 ? text : text.replace(END, ' ')));
        return this;
    }

    FixMessage withAll(FixMessage other) {
        fields.addAll(other.fields);
        return this;
    }

    /** The field's value, or null. */
    String get(int tag) {
        for (Field field : fields) {
            if (field.tag == tag) {
                return field.value;
            }
        }
        return null;
    }

    String type() {
        return get(35);
    }

    boolean is(int tag, String value) {
        return value.equals(get(tag));
    }

    /** Adds the version, length and checksum around the fields. */
    byte[] encode() {
        StringBuilder body = new StringBuilder();
        for (Field field : fields) {
            body.append(field.tag).append('=').append(field.value).append(END);
        }
        byte[] content = body.toString().getBytes(StandardCharsets.UTF_8);
        byte[] start = ("8=" + VERSION + END + "9=" + content.length + END).getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 32);
        out.writeBytes(start);
        out.writeBytes(content);
        out.writeBytes("10=%03d%c".formatted((sum(start) + sum(content)) & 0xFF, END)
                .getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    /**
     * Reads the next message. One with a wrong checksum or a malformed field is skipped, as the standard
     * says: the sender will notice the gap in sequence numbers and send it again.
     *
     * @return null at the end of the stream
     */
    static FixMessage read(InputStream in) throws IOException {
        while (true) {
            int first = in.read();
            if (first < 0) {
                return null;
            }
            ByteArrayOutputStream start = new ByteArrayOutputStream(24);
            start.write(first);
            expect(in, start, ("8=" + VERSION + END + "9=").substring(1));
            int length = 0;
            for (int b; (b = in.read()) != END; ) {
                if (b < '0' || b > '9' || (length = length * 10 + b - '0') > LARGEST_BODY) {
                    throw new FramingException("Invalid body length");
                }
                start.write(b);
            }
            start.write(END);
            if (first != '8') {
                throw new FramingException("Not a FIX message");
            }
            byte[] body = in.readNBytes(length);
            byte[] trailer = in.readNBytes(7);
            if (body.length < length || trailer.length < 7) {
                return null;
            }
            String end = new String(trailer, StandardCharsets.US_ASCII);
            if (!end.startsWith("10=") || end.charAt(6) != END) {
                throw new FramingException("Body length does not lead to a checksum");
            }
            FixMessage message = parse(new String(body, StandardCharsets.UTF_8));
            if (message != null && end.substring(3, 6).equals("%03d".formatted((sum(start.toByteArray()) + sum(body)) & 0xFF))) {
                return message;
            }
        }
    }

    private static void expect(InputStream in, ByteArrayOutputStream seen, String text) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            int b = in.read();
            if (b != text.charAt(i)) {
                throw new FramingException("Not a " + VERSION + " message");
            }
            seen.write(b);
        }
    }

    private static FixMessage parse(String body) {
        FixMessage message = new FixMessage();
        for (int at = 0; at < body.length(); ) {
            int equals = body.indexOf('=', at);
            int end = body.indexOf(END, at);
            if (equals <= at || end <= equals + 1 || equals - at > 6) {
                return null;
            }
            int tag = 0;
            for (int i = at; i < equals; i++) {
                char digit = body.charAt(i);
                if (digit < '0' || digit > '9') {
                    return null;
                }
                tag = tag * 10 + digit - '0';
            }
            message.fields.add(new Field(tag, body.substring(equals + 1, end)));
            at = end + 1;
        }
        return message.fields.isEmpty() || message.fields.getFirst().tag != 35 ? null : message;
    }

    private static int sum(byte[] bytes) {
        int sum = 0;
        for (byte b : bytes) {
            sum += b & 0xFF;
        }
        return sum;
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder();
        fields.forEach(field -> text.append(field.tag).append('=').append(field.value).append('|'));
        return text.toString();
    }
}
