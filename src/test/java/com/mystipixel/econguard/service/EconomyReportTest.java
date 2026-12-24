package com.mystipixel.econguard.service;

import com.mystipixel.econguard.data.EconomyTotals;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.TestMessages;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EconomyReportTest {

    private static final LocalDate MON = LocalDate.of(2026, 12, 21);
    private static final LocalDate TUE = MON.plusDays(1);

    @TempDir
    File folder;

    private static EconomyTotals.Day out(LocalDate day, String source, String action, boolean transfer, double amount) {
        return new EconomyTotals.Day(day, source, action, transfer, 0, amount, 0, 1);
    }

    private static EconomyTotals.Day in(LocalDate day, String source, String action, boolean transfer, double amount) {
        return new EconomyTotals.Day(day, source, action, transfer, amount, 0, 1, 0);
    }

    private static List<String> shippedOwnMoney() {
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new InputStreamReader(
                EconomyReportTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        return shipped.getStringList("economy.own-money");
    }

    @Test
    void faucetsSinksAndTheNetOfEachDay() {
        EconomyReport report = EconomyReport.of(List.of(
                in(MON, "bazaar", "sell", false, 500), out(MON, "bazaar", "buy", false, 200),
                in(TUE, "bazaar", "sell", false, 100), in(TUE, "bank", "interest", false, 40)), List.of());
        assertEquals(640, report.totalCreated());
        assertEquals(200, report.totalRemoved());
        assertEquals("sell", report.created().get(0).action());
        assertEquals(600, report.created().get(0).amount());
        assertEquals(2, report.created().get(0).count());
        assertEquals(300, report.netByDay().get(MON));
        assertEquals(140, report.netByDay().get(TUE));
        assertEquals(0, report.betweenPlayers());
    }

    @Test
    void thePlayersOwnMoneyIsNeither() {
        EconomyReport report = EconomyReport.of(List.of(
                out(MON, "bank", "deposited", false, 900), out(MON, "bank", "withdrew", false, 900),
                in(MON, "bank", "coop-received", true, 50), out(MON, "bank", "admin-set", false, 9e9),
                out(MON, "bank", "upgraded", false, 25)), shippedOwnMoney());
        assertEquals(25, report.totalRemoved());
        assertEquals(0, report.totalCreated());
        assertEquals(0, report.betweenPlayers());
    }

    @Test
    void anAuctionsMoneyOnItsWayIsNotSpent() {
        EconomyTotals.Day firstBid = out(MON, "auction", "bid", true, 300);
        EconomyTotals.Day returned = in(MON, "auction", "bid-refund", false, 100);
        EconomyTotals.Day sale = in(TUE, "auction", "auction-sale", true, 200);

        EconomyReport monday = EconomyReport.of(List.of(firstBid, returned), List.of());
        assertEquals(0, monday.totalRemoved());
        assertEquals(200, monday.held());
        assertEquals(0, monday.betweenPlayers());
        assertTrue(monday.netByDay().isEmpty());

        EconomyReport tuesday = EconomyReport.of(List.of(sale), List.of());
        assertEquals(-200, tuesday.held());
        assertEquals(200, tuesday.betweenPlayers());

        EconomyReport both = EconomyReport.of(List.of(firstBid, returned, sale), List.of());
        assertEquals(0, both.held());
        assertEquals(200, both.betweenPlayers());
    }

    @Test
    void aRefundedPurchaseWasNotSpent() {
        EconomyReport report = EconomyReport.of(List.of(out(MON, "shop", "buy", false, 100),
                out(MON, "shop", "rent", false, 5), in(MON, "shop", "buy-refund", false, 40)), List.of());
        assertEquals(65, report.totalRemoved());
        assertEquals(0, report.totalCreated());
        assertEquals(-65, report.netByDay().get(MON));
    }

    private final Ledger ledger = mock(Ledger.class);
    private final DiscordWebhook webhook = mock(DiscordWebhook.class);
    private final YamlConfiguration config = new YamlConfiguration();

    private EconomyDigest digest(LocalDateTime now) {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(webhook.enabled()).thenReturn(true);
        when(ledger.claimDigest(any())).thenReturn(true);
        return new EconomyDigest(plugin, ledger, TestMessages.bundled(folder), webhook,
                Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    @Test
    void theDigestGoesOutOnceAfterMidnightAndOnlyWhenSwitchedOn() {
        when(ledger.economy(MON, MON)).thenReturn(List.of(in(MON, "bazaar", "sell", false, 500)));
        digest(TUE.atTime(9, 0)).sendIfDue();
        verify(webhook, never()).send(anyString());

        config.set("economy.daily-digest", true);
        digest(TUE.atTime(0, 4)).sendIfDue();
        verify(webhook, never()).send(anyString());

        digest(TUE.atTime(0, 6)).sendIfDue();
        verify(webhook).send(argThat(text -> text.startsWith("[EconGuard] Economy on 2026-12-21\nPaid out by the server: $500")
                && text.contains("  bazaar/sell: ") && !text.contains("&")));

        when(ledger.digestSent(MON)).thenReturn(true);
        digest(TUE.atTime(0, 11)).sendIfDue();
        verify(webhook).send(anyString());
    }

    @Test
    void theReportListsTheLargestAndSumsTheRest() {
        java.util.ArrayList<EconomyTotals.Day> rows = new java.util.ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            rows.add(in(TUE, "jobs", "job" + i, false, i * 10));
        }
        when(ledger.economy(MON, TUE)).thenReturn(rows);
        List<String> lines = digest(TUE.atTime(12, 0)).report(2);
        assertTrue(lines.get(2).contains("jobs/job7"), lines.toString());
        assertTrue(lines.get(7).contains("2 more: &f$30"), lines.toString());
        assertEquals(List.of("&7Net change by day:", "&8  2026-12-22: &f+$280.00"), lines.subList(lines.size() - 2, lines.size()));

        when(ledger.economy(MON, TUE)).thenReturn(null);
        assertEquals(1, digest(TUE.atTime(12, 0)).report(2).size());
    }
}
