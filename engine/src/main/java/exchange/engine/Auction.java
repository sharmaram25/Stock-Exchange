package exchange.engine;

import java.util.List;

/** Finds the one price at which a book that was allowed to cross should reopen. */
public final class Auction {
    /** @param quantity how much would trade at this price; 0 if the book is not crossed */
    public record Clearing(long price, long quantity) {}

    private Auction() {}

    /**
     * The price that trades the most. If several do, the one leaving the smallest surplus, then the one
     * closest to the reference price, then the lowest. Runs once over each side.
     *
     * @param bids highest first
     * @param asks lowest first
     */
    public static Clearing clear(List<View.Level> bids, List<View.Level> asks, long reference) {
        Clearing best = new Clearing(0, 0);
        long bestSurplus = 0;
        // Going up through the prices, sellers join and buyers drop out.
        long demand = 0;
        for (View.Level bid : bids) {
            demand += bid.quantity();
        }
        long supply = 0;
        int ask = 0;
        int bid = bids.size() - 1;
        while (bid >= 0) {
            boolean takeAsk = ask < asks.size() && asks.get(ask).price() <= bids.get(bid).price();
            long price = takeAsk ? asks.get(ask).price() : bids.get(bid).price();
            while (ask < asks.size() && asks.get(ask).price() <= price) {
                supply += asks.get(ask++).quantity();
            }
            long quantity = Math.min(demand, supply);
            long surplus = Math.abs(demand - supply);
            if (quantity > best.quantity
                    || quantity > 0 && quantity == best.quantity
                            && (surplus < bestSurplus
                                    || surplus == bestSurplus
                                            && Math.abs(price - reference) < Math.abs(best.price - reference))) {
                best = new Clearing(price, quantity);
                bestSurplus = surplus;
            }
            while (bid >= 0 && bids.get(bid).price() <= price) {
                demand -= bids.get(bid--).quantity();
            }
        }
        return best;
    }
}
