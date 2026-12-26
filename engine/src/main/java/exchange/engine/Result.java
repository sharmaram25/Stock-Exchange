package exchange.engine;

/**
 * The answer to one command. A retry with the same idempotency key gets an equal object.
 *
 * @param sequence        sequence of the command that was executed; the new order or account ID where relevant
 * @param reason          why it was rejected, or why an accepted order's remainder was cancelled
 * @param filledQuantity  shares traded immediately
 * @param filledValue     sum of price x quantity over those trades
 * @param restingQuantity shares left in the book
 */
public record Result(
        long sequence, boolean accepted, Reason reason, long filledQuantity, long filledValue, long restingQuantity) {

    static Result ok(long sequence) {
        return new Result(sequence, true, Reason.NONE, 0, 0, 0);
    }

    static Result rejected(long sequence, Reason reason) {
        return new Result(sequence, false, reason, 0, 0, 0);
    }
}
