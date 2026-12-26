package exchange.market;

import exchange.engine.AccountKind;
import exchange.engine.Auction;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.Event;
import exchange.engine.Result;
import exchange.engine.Side;
import exchange.engine.StateCodec;
import exchange.engine.View;
import exchange.log.TimeMachine.Moment;
import java.util.ArrayList;
import java.util.List;

/** Describes one moment of the past for the screen. Other guests stay anonymous. */
public final class Rewind {
    private Rewind() {}

    /**
     * @param instrument the book to show if the command was not about an instrument
     * @param viewer     the account asking, or -1
     */
    public static Messages.Moment describe(Moment moment, int instrument, long viewer, long earliest, long latest) {
        Engine engine = moment.engine();
        List<Messages.LevelChange> changed = new ArrayList<>();
        List<Messages.Trade> trades = new ArrayList<>();
        int shown = instrument;
        for (Event event : moment.events()) {
            switch (event) {
                case Event.OrderAccepted e -> shown = e.instrument();
                case Event.PhaseChanged e -> shown = e.instrument();
                case Event.LevelChanged e -> {
                    shown = e.instrument();
                    changed.add(new Messages.LevelChange(
                            e.instrument(), e.side(), e.price(), e.quantity(), e.orders()));
                }
                case Event.Trade e -> trades.add(new Messages.Trade(
                        e.index(), e.instrument(), e.price(), e.quantity(), e.takerSide(), moment.timestamp()));
                default -> { }
            }
        }
        return new Messages.Moment(
                moment.sequence(), earliest, latest, moment.timestamp(), step(moment, viewer), book(engine, shown),
                changed, trades, StateCodec.hash(engine));
    }

    private static Messages.Step step(Moment moment, long viewer) {
        Engine engine = moment.engine();
        Result result = moment.result();
        return switch (moment.command()) {
            case null -> null;
            case Command.ListInstrument c ->
                    step("LIST", null, c.symbol(), null, null, 0, 0, 0, result);
            case Command.BeginTerm c -> step("LEAD", "machine " + c.leader(), null, null, null, 0, 0, 0, result);
            case Command.Reopen c -> step("REOPEN", null, Market.LISTINGS.get(c.instrument()).symbol(),
                    null, null, 0, 0, 0, result);
            case Command.OpenAccount c ->
                    step("OPEN", c.kind() == AccountKind.BOT ? c.name() : name(engine, result.sequence(), viewer),
                            null, null, null, 0, 0, 0, result);
            case Command.CloseAccount c -> step("CLOSE", c.account() == viewer ? "you" : "a guest",
                    null, null, null, 0, 0, 0, result);
            case Command.PlaceOrder c -> step("PLACE", name(engine, c.account(), viewer),
                    c.instrument() >= 0 && c.instrument() < Market.LISTINGS.size()
                            ? Market.LISTINGS.get(c.instrument()).symbol() : null,
                    c.side(), c.type(), c.price(), c.quantity(), moment.sequence(), result);
            case Command.CancelOrder c ->
                    step("CANCEL", name(engine, c.account(), viewer), null, null, null, 0, 0, c.order(), result);
        };
    }

    private static Messages.Step step(String kind, String who, String symbol, Side side,
            exchange.engine.OrderType type, long price, long quantity, long order, Result result) {
        return new Messages.Step(kind, who, symbol, side, type, price, quantity, order,
                result.accepted(), result.reason(), result.filledQuantity(), result.restingQuantity());
    }

    private static String name(Engine engine, long account, long viewer) {
        if (account == viewer) {
            return "you";
        }
        View.Account found = engine.account(account);
        return found != null && found.kind() == AccountKind.BOT ? found.name() : "a guest";
    }

    private static Messages.Book book(Engine engine, int instrument) {
        Market.Listing listing = Market.LISTINGS.get(instrument);
        List<View.Instrument> listed = engine.instruments();
        if (instrument >= listed.size()) {
            return new Messages.Book(instrument, listing.symbol(), listing.name(), listing.openingPrice(),
                    listing.openingPrice(), List.of(), List.of(), null);
        }
        long traded = listed.get(instrument).lastPrice();
        List<View.Level> bids = engine.depth(instrument, Side.BUY);
        List<View.Level> asks = engine.depth(instrument, Side.SELL);
        long ends = listed.get(instrument).auctionEnds();
        Auction.Clearing clearing = Auction.clear(bids, asks, listed.get(instrument).referencePrice());
        return new Messages.Book(instrument, listing.symbol(), listing.name(),
                traded > 0 ? traded : listing.openingPrice(), listing.openingPrice(),
                levels(bids), levels(asks),
                ends == 0 ? null : new Messages.Halt(instrument, ends, clearing.price(), clearing.quantity()));
    }

    private static List<Messages.Level> levels(List<View.Level> levels) {
        return levels.stream()
                .map(level -> new Messages.Level(level.price(), level.quantity(), level.orders())).toList();
    }
}
