package com.mystipixel.econguard.hooks;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Sources;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** What a player-to-player payment looks like in the ledger, whichever plugin moved the money. */
final class PayRows {

    private PayRows() {
    }

    /**
     * The two ledger rows of one payment: money leaving the payer, then reaching the receiver.
     *
     * @param profile the profile a player is on right now, or null when unknown
     */
    static List<MoneyEvent> transfer(UUID payer, String payerName, UUID receiver, String receiverName, double amount,
                                     Function<UUID, String> profile) {
        if (payer == null || receiver == null || payer.equals(receiver) || !(amount > 0) || Double.isInfinite(amount)) {
            return List.of();
        }
        String paidFrom = profile.apply(payer);
        String paidTo = profile.apply(receiver);
        return List.of(
                MoneyEvent.builder(payer, payerName).source(Sources.PAY).action("pay").amount(amount)
                        .incoming(false).counterparty(receiver, receiverName).profiles(paidFrom, paidTo).build(),
                MoneyEvent.builder(receiver, receiverName).source(Sources.PAY).action("pay").amount(amount)
                        .incoming(true).counterparty(payer, payerName).profiles(paidTo, paidFrom).build());
    }
}
