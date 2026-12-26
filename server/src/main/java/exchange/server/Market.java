package exchange.server;

import exchange.core.ExchangeCore;
import exchange.engine.AccountKind;
import exchange.engine.Command;
import exchange.engine.Engine;
import exchange.engine.View;
import java.util.Collections;
import java.util.List;

/** The fictional instruments and bots every new exchange starts with. */
public final class Market {
    /** @param openingPrice in ticks (cents); also the price bots drift back towards */
    public record Listing(String symbol, String name, long openingPrice) {}

    public static final List<Listing> LISTINGS = List.of(
            new Listing("NIMBLO", "Nimblo Robotics", 14_250),
            new Listing("QUILLO", "Quillo Paper", 3_820),
            new Listing("OSKARA", "Oskara Foods", 7_615),
            new Listing("TERVIX", "Tervix Energy", 21_040),
            new Listing("BRUMEL", "Brumel Shipping", 5_490));

    /** Two makers quote both sides of every book; the taker trades against them. */
    public static final List<String> BOTS = List.of("maker-1", "maker-2", "taker");

    private static final long BOT_CASH = 1_000_000_000_000L;
    private static final long BOT_SHARES = 10_000_000L;

    private Market() {}

    /** Lists instruments and opens bot accounts, skipping whatever recovery already brought back. */
    static void open(ExchangeCore core) {
        List<View.Instrument> listed = core.query(Engine::instruments).join();
        for (Listing listing : LISTINGS.subList(Math.min(listed.size(), LISTINGS.size()), LISTINGS.size())) {
            core.submit(new Command.ListInstrument(listing.symbol(), listing.name())).join();
        }
        List<String> accounts = core.query(Engine::accounts).join().stream()
                .filter(account -> account.kind() == AccountKind.BOT).map(View.Account::name).toList();
        for (String bot : BOTS) {
            if (!accounts.contains(bot)) {
                core.submit(new Command.OpenAccount(
                        AccountKind.BOT, bot, BOT_CASH, Collections.nCopies(LISTINGS.size(), BOT_SHARES), 64)).join();
            }
        }
    }

    /** The instrument ID, or -1. */
    public static int instrument(String symbol) {
        for (int i = 0; i < LISTINGS.size(); i++) {
            if (LISTINGS.get(i).symbol().equals(symbol)) {
                return i;
            }
        }
        return -1;
    }
}
