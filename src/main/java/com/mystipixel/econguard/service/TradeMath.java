package com.mystipixel.econguard.service;

/** The arithmetic of an exchange, apart from Bukkit so it can be tested without a server. */
final class TradeMath {

    private TradeMath() {
    }

    /**
     * How much of the coins a player netted in a trade is a gain, for the checks: the coins less what the
     * items they handed over were worth. Selling a 1M item for 1M is no gain; selling a 1 coin item for a
     * billion is nearly all gain. Items nobody can price count for nothing, so they never excuse a payment.
     *
     * @param netCoins the coins this player came out with
     * @param gave     this player's items
     * @param got      the items this player received
     */
    static double coinGain(double netCoins, ItemWorth gave, ItemWorth got) {
        // items taken in return already offset what was given, and count on their own through itemGain
        double sold = Math.max(0, gave.value() - got.value());
        if (!Double.isFinite(sold)) {
            return netCoins > 0 ? netCoins : 0; // a nonsense price excuses nothing
        }
        double gain = netCoins - sold;
        return gain > 0 && Double.isFinite(gain) ? gain : 0;
    }

    /**
     * How much a buyer gained by paying less than the items were worth. Prices move and a good deal is not
     * a gift, so nothing counts until the price is under {@code gap} of the worth (0.5: less than half).
     * Unpriced items add nothing, so this is never more than the priced part shows.
     */
    static double bargain(double paid, ItemWorth got, double gap) {
        double worth = got.value();
        if (!(worth > 0) || !Double.isFinite(worth) || !(paid < worth * share(gap))) {
            return 0;
        }
        return worth - paid;
    }

    /**
     * How much of a sale's price is a gain for the seller: the price less the item's worth, once the worth
     * is under {@code gap} of the price. A price nearer the worth than that is a fair sale and no gain.
     * Items nobody can price count for nothing, so the whole price is a gain.
     */
    static double saleGain(double paid, ItemWorth sold, double gap) {
        double worth = sold.value();
        if (Double.isFinite(worth) && worth >= paid * share(gap)) {
            return 0;
        }
        return coinGain(paid, sold, ItemWorth.NOTHING);
    }

    // a share outside 0..1 would stop every sale counting or count every coin twice over
    private static double share(double gap) {
        return gap > 0 && gap <= 1 ? gap : 0.5;
    }

    /**
     * How much item value a player gained in a trade, for the checks. It is what their items were worth
     * more than the ones they gave, capped by how far ahead they came out overall, so items paid for in
     * coins count for nothing. Coins a player nets are already a money row and are not counted again.
     *
     * <p>A player who handed over items nobody can price may have paid in full with them, so nothing is
     * counted for that player.
     *
     * @param paid     coins this player handed over
     * @param received coins this player got
     * @param gave     this player's items
     * @param got      the items this player received
     */
    static double itemGain(double paid, double received, ItemWorth gave, ItemWorth got) {
        if (gave.unvalued() > 0) {
            return 0;
        }
        return pricedGain(paid, received, gave, got);
    }

    /**
     * The gain {@link #itemGain} leaves out because the player gave something nobody can price: how far
     * ahead they came out if that was worth nothing. 0 when everything they gave has a price.
     */
    static double uncountedGain(double paid, double received, ItemWorth gave, ItemWorth got) {
        return gave.unvalued() > 0 ? pricedGain(paid, received, gave, got) : 0;
    }

    private static double pricedGain(double paid, double received, ItemWorth gave, ItemWorth got) {
        double items = got.value() - gave.value();
        double overall = (received + got.value()) - (paid + gave.value());
        double gain = Math.min(items, overall);
        return gain > 0 && Double.isFinite(gain) ? gain : 0;
    }
}
