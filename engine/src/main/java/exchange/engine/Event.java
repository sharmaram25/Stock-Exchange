package exchange.engine;

/** What a command changed, in the order it happened. */
public sealed interface Event {

    record InstrumentListed(int instrument, String symbol, String name) implements Event {}

    record AccountOpened(long account, AccountKind kind, String name) implements Event {}

    record AccountClosed(long account) implements Event {}

    record OrderAccepted(
            long order, long account, int instrument, Side side, OrderType type, long price, long quantity)
            implements Event {}

    record OrderRejected(long order, long account, Reason reason) implements Event {}

    /** @param auctionEnds when a halted instrument may reopen, or 0 when it trades normally */
    record PhaseChanged(int instrument, long auctionEnds, long referencePrice) implements Event {}

    /**
     * In an auction both orders were waiting; the one placed later counts as the taker.
     *
     * @param index position among the trades caused by the same command, starting at 0
     */
    record Trade(
            int index,
            int instrument,
            long price,
            long quantity,
            long makerOrder,
            long makerAccount,
            long takerOrder,
            long takerAccount,
            Side takerSide)
            implements Event {}

    record OrderCancelled(long order, long account, int instrument, long quantity, Reason reason) implements Event {}

    /** New totals for one price level; both are 0 when the level is gone. */
    record LevelChanged(int instrument, Side side, long price, long quantity, int orders) implements Event {}

    record CashChanged(long account, long available, long reserved) implements Event {}

    record HoldingChanged(long account, int instrument, long available, long reserved) implements Event {}
}
