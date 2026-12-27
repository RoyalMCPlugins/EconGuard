package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Sources;

/** Coop bank money a member takes out that another member had put in, as RoyalSkyblock and RoyalBank report it. */
public final class CoopBank {

    static final String SOURCE = Sources.BANK;
    static final String ACTION = "coop-received";

    private CoopBank() {
    }

    public static boolean isShare(MoneyEvent event) {
        return event.incoming() && event.hasCounterparty() && SOURCE.equals(event.source())
                && ACTION.equals(event.action());
    }

    /** A share that was recorded as no gain, see {@link CountedNote}. */
    public static boolean isUncountedShare(MoneyEvent event) {
        return isShare(event) && event.amount() > 0 && CountedNote.counted(event.amount(), event.note()) == 0;
    }
}
