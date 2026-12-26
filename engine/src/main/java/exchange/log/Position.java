package exchange.log;

/** A place between two records: just after the one with this sequence number, at this byte of the log. */
public record Position(long sequence, long offset) {
    /** Before the first record. */
    public static final Position START = new Position(0, LogFormat.FILE_HEADER);
}
