package exchange.engine;

public enum OrderType {
    /** Trades at the limit price or better; any remainder rests in the book. */
    LIMIT,
    /** Trades at whatever is available now; any remainder is cancelled. */
    MARKET
}
