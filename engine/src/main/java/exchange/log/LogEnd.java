package exchange.log;

import java.io.IOException;

/**
 * What a log holds, up to its last whole record.
 *
 * @param latestTime      the highest timestamp in it
 * @param incompleteBytes how much was cut off, because a crash had interrupted writing it
 */
public record LogEnd(Position position, Terms terms, long latestTime, long incompleteBytes) {
    /** Starts the log if it is new, checks every record, and cuts off an incomplete one at the end. */
    public static LogEnd find(LogStore log) throws IOException {
        if (log.size() < LogRecords.fileHeader().remaining()) {
            log.truncate(0);
            log.append(LogRecords.fileHeader());
            log.sync();
        }
        Terms terms = new Terms();
        long latest = 0;
        LogReader reader = LogReader.over(log, 0, 0);
        for (long before = reader.offset(); reader.next(); before = reader.offset()) {
            if (reader.begunTerm() > 0) {
                terms.begin(reader.begunTerm(), new Position(reader.sequence() - 1, before));
            }
            latest = Math.max(latest, reader.timestamp());
        }
        if (reader.offset() < log.size()) {
            log.truncate(reader.offset());
            log.sync();
        }
        return new LogEnd(new Position(reader.sequence(), reader.offset()), terms, latest, reader.incompleteBytes());
    }
}
