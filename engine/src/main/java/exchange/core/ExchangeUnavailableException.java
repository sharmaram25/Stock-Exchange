package exchange.core;

/** The command was refused before it was logged, so it definitely did not happen. */
public final class ExchangeUnavailableException extends RuntimeException {
    public ExchangeUnavailableException(String message) {
        super(message);
    }
}
