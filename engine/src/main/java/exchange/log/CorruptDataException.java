package exchange.log;

import java.io.IOException;

/** Stored data is damaged in a way that a killed process cannot explain, so starting would be unsafe. */
public final class CorruptDataException extends IOException {
    public CorruptDataException(String message) {
        super(message);
    }
}
