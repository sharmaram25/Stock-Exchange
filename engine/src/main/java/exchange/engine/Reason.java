package exchange.engine;

/** Why a command was rejected, or why an order was cancelled. */
public enum Reason {
    NONE,
    INVALID_QUANTITY,
    INVALID_PRICE,
    INVALID_AMOUNT,
    OVERFLOW,
    INSUFFICIENT_CASH,
    INSUFFICIENT_SHARES,
    UNKNOWN_ACCOUNT,
    UNKNOWN_INSTRUMENT,
    UNKNOWN_ORDER,
    DUPLICATE_SYMBOL,
    KEY_REUSED,
    COMMAND_LIMIT,
    NOT_HALTED,
    TOO_EARLY,
    // Cancellation reasons
    REQUESTED,
    SELF_MATCH,
    NO_LIQUIDITY,
    /** Trading is halted; also refuses market orders meanwhile, because there is no price to trade at. */
    HALTED,
    ACCOUNT_CLOSED
}
