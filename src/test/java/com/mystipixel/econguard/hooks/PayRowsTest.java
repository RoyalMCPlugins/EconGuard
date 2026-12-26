package com.mystipixel.econguard.hooks;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Sources;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PayRowsTest {
    private final UUID payer = UUID.randomUUID();
    private final UUID receiver = UUID.randomUUID();

    private final Map<UUID, String> on = new HashMap<>();

    @Test
    void aPaymentIsOneRowForEachSide() {
        List<MoneyEvent> rows = PayRows.transfer(payer, "Seller", receiver, "Buyer", 80_000, on::get);
        assertEquals(2, rows.size());
        MoneyEvent out = rows.get(0);
        assertEquals(payer, out.player());
        assertFalse(out.incoming());
        assertEquals(receiver, out.counterparty());
        assertEquals("Buyer", out.counterpartyName());
        MoneyEvent in = rows.get(1);
        assertEquals(receiver, in.player());
        assertTrue(in.incoming());
        assertEquals(payer, in.counterparty());
        for (MoneyEvent row : rows) {
            assertEquals(Sources.PAY, row.source());
            assertEquals(80_000, row.amount(), 1e-9);
        }
    }

    @Test
    void nothingIsRecordedWithoutTwoAccountsAndARealAmount() {
        assertTrue(PayRows.transfer(payer, "Seller", payer, "Seller", 10, on::get).isEmpty());
        assertTrue(PayRows.transfer(payer, "Seller", null, "Buyer", 10, on::get).isEmpty());
        assertTrue(PayRows.transfer(payer, "Seller", receiver, "Buyer", 0, on::get).isEmpty());
        assertTrue(PayRows.transfer(payer, "Seller", receiver, "Buyer", Double.NaN, on::get).isEmpty());
        assertTrue(PayRows.transfer(payer, "Seller", receiver, "Buyer", Double.POSITIVE_INFINITY, on::get).isEmpty());
    }

    @Test
    void eachRowNamesItsOwnProfileFirst() {
        on.put(payer, "solo");
        List<MoneyEvent> rows = PayRows.transfer(payer, "Seller", receiver, "Buyer", 5, on::get);
        assertEquals("solo", rows.get(0).profile());
        assertNull(rows.get(0).counterpartyProfile(), "the receiver is offline or their profile is loading");
        assertNull(rows.get(1).profile());
        assertEquals("solo", rows.get(1).counterpartyProfile());
    }
}
