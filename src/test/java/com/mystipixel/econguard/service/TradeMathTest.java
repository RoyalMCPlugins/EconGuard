package com.mystipixel.econguard.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TradeMathTest {

    private static final ItemWorth NOTHING = ItemWorth.NOTHING;

    private static ItemWorth worth(double value) {
        return new ItemWorth(value, 0);
    }

    @Test
    void itemsForNothingCountInFull() {
        assertEquals(1_000_000, TradeMath.itemGain(0, 0, NOTHING, worth(1_000_000)));
        assertEquals(0, TradeMath.itemGain(0, 0, worth(1_000_000), NOTHING), "the giver gained nothing");
    }

    @Test
    void itemsPaidForInCoinsCountForNothing() {
        assertEquals(0, TradeMath.itemGain(1_000_000, 0, NOTHING, worth(1_000_000)));
        assertEquals(0, TradeMath.itemGain(0, 1_000_000, worth(1_000_000), NOTHING));
    }

    @Test
    void aFairSwapCountsForNothingOnEitherSide() {
        assertEquals(0, TradeMath.itemGain(0, 0, worth(500), worth(500)));
    }

    @Test
    void anUnderpaidItemCountsForTheDifference() {
        assertEquals(1_000_000, TradeMath.itemGain(1_000_000, 0, NOTHING, worth(2_000_000)));
        assertEquals(300, TradeMath.itemGain(0, 0, worth(700), worth(1_000)));
    }

    @Test
    void coinsReceivedAreNotCountedAgainAsItemValue() {
        // items and coins for nothing: the coins are a money row, only the items are counted here
        assertEquals(1_000_000, TradeMath.itemGain(0, 1_000_000, NOTHING, worth(1_000_000)));
        // sold items below their worth: the seller's coins are money, there is no item gain
        assertEquals(0, TradeMath.itemGain(0, 1_000_000, worth(2_000_000), NOTHING));
    }

    @Test
    void aPlayerWhoGaveUnpricedItemsMayHavePaidInFull() {
        assertEquals(0, TradeMath.itemGain(0, 0, new ItemWorth(0, 1), worth(1_000_000)));
        // unpriced items received add nothing, but do not hide a priced gain
        assertEquals(500, TradeMath.itemGain(0, 0, NOTHING, new ItemWorth(500, 3)));
    }

    @Test
    void sellingAnItemForWhatItIsWorthIsNoCoinGain() {
        assertEquals(0, TradeMath.coinGain(1_000_000, worth(1_000_000), NOTHING));
        assertEquals(0, TradeMath.coinGain(900_000, worth(1_000_000), NOTHING), "sold below its worth");
    }

    @Test
    void sellingACheapItemForAFortuneIsNearlyAllGain() {
        assertEquals(999_999_999, TradeMath.coinGain(1_000_000_000, worth(1), NOTHING));
        assertEquals(1_000_000, TradeMath.coinGain(2_000_000, worth(1_000_000), NOTHING));
    }

    @Test
    void coinsForNothingAreAllGain() {
        assertEquals(500, TradeMath.coinGain(500, NOTHING, NOTHING));
    }

    @Test
    void unpricedItemsNeverExcuseAPayment() {
        assertEquals(1_000_000, TradeMath.coinGain(1_000_000, new ItemWorth(0, 5), NOTHING));
    }

    @Test
    void aNonsensePriceExcusesNothing() {
        assertEquals(1_000_000, TradeMath.coinGain(1_000_000, worth(Double.POSITIVE_INFINITY), NOTHING));
    }

    @Test
    void coinAndItemGainsAddUpToHowFarAheadThePlayerCameOut() {
        // gave a 0.5M item, got 1M coins and a 1M item: 1.5M ahead
        ItemWorth gave = worth(500_000);
        ItemWorth got = worth(1_000_000);
        double total = TradeMath.coinGain(1_000_000, gave, got) + TradeMath.itemGain(0, 1_000_000, gave, got);
        assertEquals(1_500_000, total);
        // gave a 2M item, got 1M coins and a 0.5M item: behind, so nothing
        assertEquals(0, TradeMath.coinGain(1_000_000, worth(2_000_000), worth(500_000))
                + TradeMath.itemGain(0, 1_000_000, worth(2_000_000), worth(500_000)));
    }

    @Test
    void aBuyerGainsWhatTheyPaidFarBelowTheWorth() {
        assertEquals(999_000, TradeMath.bargain(1_000, worth(1_000_000), 0.5));
        assertEquals(0, TradeMath.bargain(1_000_000, worth(1_000_000), 0.5), "a fair price");
        assertEquals(0, TradeMath.bargain(900_000, worth(1_000_000), 0.5), "a good deal is not a gift");
        assertEquals(0, TradeMath.bargain(500_000, worth(1_000_000), 0.5), "exactly half is still a deal");
        assertEquals(500_001, TradeMath.bargain(499_999, worth(1_000_000), 0.5));
        assertEquals(0, TradeMath.bargain(2_000_000, worth(1_000_000), 0.5), "overpaying is the seller's gain");
        assertEquals(0, TradeMath.bargain(10, new ItemWorth(0, 1), 0.5), "nobody knows what it is worth");
        assertEquals(0, TradeMath.bargain(10, worth(Double.POSITIVE_INFINITY), 0.5), "a nonsense price");
        assertEquals(100_000, TradeMath.bargain(900_000, worth(1_000_000), 1.0), "a share of 1 counts every coin");
    }

    @Test
    void aSellerGainsWhatTheyWerePaidFarAboveTheWorth() {
        assertEquals(999_999_000, TradeMath.saleGain(1_000_000_000, worth(1_000), 0.5));
        assertEquals(0, TradeMath.saleGain(1_000_000, worth(1_000_000), 0.5), "a fair price");
        assertEquals(0, TradeMath.saleGain(1_200_000, worth(1_000_000), 0.5), "a good sale is not a payment");
        assertEquals(0, TradeMath.saleGain(2_000_000, worth(1_000_000), 0.5), "exactly double is still a sale");
        assertEquals(1_000_001, TradeMath.saleGain(2_000_001, worth(1_000_000), 0.5));
        assertEquals(0, TradeMath.saleGain(1_000, worth(1_000_000), 0.5), "sold too cheap is the buyer's gain");
        assertEquals(5_000, TradeMath.saleGain(5_000, new ItemWorth(0, 1), 0.5), "unpriced excuses nothing");
        assertEquals(5_000, TradeMath.saleGain(5_000, worth(Double.NaN), 0.5), "a nonsense price excuses nothing");
        assertEquals(200_000, TradeMath.saleGain(1_200_000, worth(1_000_000), 1.0));
    }

    @Test
    void aShareThatMakesNoSenseFallsBackToHalf() {
        assertEquals(0, TradeMath.bargain(900_000, worth(1_000_000), 0));
        assertEquals(0, TradeMath.bargain(900_000, worth(1_000_000), 7));
        assertEquals(0, TradeMath.saleGain(1_200_000, worth(1_000_000), Double.NaN));
    }

    @Test
    void theGainLeftOutForUnpricedItemsIsKnown() {
        ItemWorth junk = new ItemWorth(0, 1);
        assertEquals(0, TradeMath.itemGain(0, 0, junk, worth(1_000_000)));
        assertEquals(1_000_000, TradeMath.uncountedGain(0, 0, junk, worth(1_000_000)));
        assertEquals(400_000, TradeMath.uncountedGain(600_000, 0, junk, worth(1_000_000)), "less what was paid");
        assertEquals(0, TradeMath.uncountedGain(0, 0, NOTHING, worth(1_000_000)), "counted already");
        assertEquals(0, TradeMath.uncountedGain(0, 0, worth(5), worth(1_000_000)), "counted already");
    }
}
