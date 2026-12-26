package exchange.engine;

import java.util.List;
import java.util.UUID;

/**
 * Everything that can change engine state. The sequence number and timestamp are supplied next to the
 * command by the caller, never read from a clock here, so replaying a log reproduces the same state.
 */
public sealed interface Command {

    /**
     * Adds a tradable instrument. Its ID is its position in listing order, starting at 0.
     *
     * @param referencePrice  what the first price moves are measured against
     * @param bandBasisPoints how far a trade may be from the reference price, in hundredths of a percent,
     *                        before trading halts; 0 means never
     * @param auctionMillis   how long a halt collects orders before it can reopen
     */
    record ListInstrument(String symbol, String name, long referencePrice, int bandBasisPoints, long auctionMillis)
            implements Command {
        /** Without price limits. */
        public ListInstrument(String symbol, String name) {
            this(symbol, name, 0, 0, 0);
        }
    }

    /**
     * Says that a machine became the leader of the cluster. Changes nothing in the market, but once it is
     * on a majority of the machines, so is everything before it.
     */
    record BeginTerm(long term, int leader) implements Command {}

    /** Ends a halt that has lasted long enough: matches everything that crosses at one price. */
    record Reopen(int instrument) implements Command {}

    /**
     * Creates an account holding newly issued cash and shares. The account ID is this command's sequence.
     *
     * @param holdings shares per instrument ID; may be shorter than the instrument list
     * @param keyLimit how many idempotency keys to remember; for guests, also the total command allowance
     */
    record OpenAccount(AccountKind kind, String name, long cash, List<Long> holdings, int keyLimit)
            implements Command {
        public OpenAccount {
            holdings = List.copyOf(holdings);
        }
    }

    /** Cancels the account's open orders and removes its remaining cash and shares from circulation. */
    record CloseAccount(long account) implements Command {}

    /** A command sent by a trader, carrying a key that makes retries safe. */
    sealed interface Trader extends Command {
        long account();

        UUID key();
    }

    /** The order ID is this command's sequence. {@code price} is ignored and must be 0 for market orders. */
    record PlaceOrder(long account, UUID key, int instrument, Side side, OrderType type, long price, long quantity)
            implements Trader {}

    record CancelOrder(long account, UUID key, long order) implements Trader {}
}
