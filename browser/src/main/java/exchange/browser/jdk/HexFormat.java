package exchange.browser.jdk;

/** The one use the engine makes of java.util.HexFormat. */
public final class HexFormat {
    private static final HexFormat LOWER_CASE = new HexFormat();

    private HexFormat() {}

    public static HexFormat of() {
        return LOWER_CASE;
    }

    public String formatHex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            text.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }
}
