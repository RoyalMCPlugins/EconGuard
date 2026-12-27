package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.ItemTransfer;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Trade;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.data.LinkedAccounts;
import com.mystipixel.econguard.message.TestMessages;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What a report leads to with RoyalSkyblock on the server, and that nothing of it happens without. */
class SkyblockProfilesTest {

    @TempDir
    Path folder;

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final YamlConfiguration config = new YamlConfiguration();
    private final PretendSkyblock skyblock = new PretendSkyblock();
    private final ItemValuer prices = mock(ItemValuer.class);
    private Alerter alerter;
    private Ledger ledger;
    private SkyblockProfiles profiles;
    private EconGuardService service;
    private MockedStatic<Bukkit> bukkit;

    // both accounts are new, so every check looks at them
    @BeforeEach
    void setUp() {
        config.set("detection.large-transaction", 0);
        config.set("detection.young-incoming-transfer", 100.0);
        config.set("detection.velocity.threshold", 100.0);
        config.set("detection.counterparty.threshold", 100.0);
        config.set("detection.returned-items.threshold", 100.0);
        config.set("detection.item-transfers.enabled", false);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.isEnabled()).thenReturn(true);
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        Answer<BukkitTask> inline = invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return null;
        };
        when(scheduler.runTask(any(), any(Runnable.class))).thenAnswer(inline);
        when(scheduler.runTaskAsynchronously(any(), any(Runnable.class))).thenAnswer(inline);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        Player online = mock(Player.class);
        when(online.getFirstPlayed()).thenReturn(System.currentTimeMillis());
        bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenReturn(online);

        ledger = new Ledger(plugin);
        assertTrue(ledger.connect());
        alerter = mock(Alerter.class);
        profiles = new SkyblockProfiles(plugin, skyblock);
        AbuseMonitor monitor = new AbuseMonitor(plugin, ledger, alerter,
                TestMessages.bundled(folder.resolve("messages").toFile()), profiles, Clock.systemUTC());
        service = new EconGuardService(plugin, ledger, monitor,
                new LinkedAccounts(plugin, ledger, Clock.systemUTC()), prices);
    }

    @AfterEach
    void tearDown() {
        ledger.close();
        bukkit.close();
    }

    private String on(UUID player, String gamemode) {
        UUID profile = skyblock.create(player, gamemode);
        skyblock.join(player, profile);
        return profile.toString();
    }

    private static MoneyEvent paid(UUID to, String toProfile, UUID from, String fromProfile, double amount) {
        return money("pay", "pay", to, toProfile, from, fromProfile, amount);
    }

    private static MoneyEvent money(String source, String action, UUID to, String toProfile, UUID from,
                                    String fromProfile, double amount) {
        return MoneyEvent.builder(to, "to").source(source).action(action).amount(amount).incoming(true)
                .counterparty(from, "from").profiles(toProfile, fromProfile).build();
    }

    private MoneyEvent coopShare(double amount) {
        return money("bank", "coop-received", alice, null, bob, null, amount);
    }

    @Test
    void anIronmanProfileGettingMoneyFromSomebodyIsAnnouncedOnceAndNotFlagged() {
        String ironman = on(alice, "ironman");
        service.record(paid(alice, ironman, bob, null, 5));
        service.record(paid(alice, ironman, bob, null, 6));
        verify(alerter, times(1)).alert(contains("$5.00 &7from &ffrom &7via pay on an Ironman profile"));
        verify(alerter, never()).flagged(anyString());

        service.record(paid(alice, ironman, bob, null, 900));
        verify(alerter, times(1)).alert(contains("$900.00")); // a small payment hides no large one

        service.record(paid(alice, ironman, UUID.randomUUID(), null, 7));
        verify(alerter, times(1)).alert(contains("$7.00"));
    }

    @Test
    void otherProfilesAndUnknownOnesAreNotAnnounced() {
        service.record(paid(alice, on(alice, "solo"), bob, null, 5));
        String ironman = on(alice, "ironman");
        service.record(paid(alice, null, bob, ironman, 5));
        service.record(MoneyEvent.builder(alice, "to").source("shop").action("sell").amount(5).incoming(true)
                .profiles(ironman, null).build());
        service.record(MoneyEvent.builder(alice, "to").source("pay").action("pay").amount(5).incoming(false)
                .counterparty(bob, "from").profiles(ironman, null).build());
        config.set("detection.ironman-gains.enabled", false);
        service.record(paid(alice, ironman, bob, null, 5));
        verify(alerter, never()).alert(anyString());
    }

    @Test
    void aSalePaidOutWhileTheSellerIsOnAnotherProfileIsStillSeen() {
        String ironman = on(alice, "ironman");
        on(alice, "solo");
        service.record(paid(alice, ironman, bob, null, 5));
        skyblock.settle();
        verify(alerter).alert(contains("Ironman"));

        String coop = on(bob, "coop");
        on(bob, "solo");
        service.record(paid(bob, coop, alice, null, 5));
        skyblock.setUnreadable(true);
        service.record(paid(alice, ironman, UUID.randomUUID(), null, 5));
        skyblock.settle();
        verify(alerter, times(1)).alert(anyString());
    }

    @Test
    void aReportFromAnotherThreadIsCheckedToo() {
        String ironman = on(alice, "ironman");
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        when(scheduler.runTask(any(), any(Runnable.class))).thenAnswer(invocation -> {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            invocation.<Runnable>getArgument(1).run();
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            return null;
        });
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
        service.record(paid(alice, ironman, bob, null, 5));
        service.record(ItemTransfer.of(bob, "bob", alice, "alice", "gift", null).description("1x ELYTRA")
                .profiles(null, ironman));
        verify(alerter).alert(contains("$5.00"));
        verify(alerter).alert(contains("1x ELYTRA"));
    }

    @Test
    void aNewAccountEmptyingACoopBankIsShownWhoeverPaidIn() {
        on(alice, "coop");
        config.set("detection.counterparty.threshold", 1_000.0);
        for (int i = 0; i < 4; i++) {
            service.record(money("bank", "coop-received", alice, null, UUID.randomUUID(), null, 30));
        }
        verify(alerter, times(1)).alert(contains("(new account) took &f$120.00"));
        verify(alerter, never()).flagged(anyString());
    }

    @Test
    void itemsReachingAnIronmanProfileAreAnnounced() {
        String solo = on(bob, "solo");
        String ironman = on(alice, "ironman");
        service.record(ItemTransfer.of(bob, "bob", alice, "alice", "gift", null).description("1x ELYTRA")
                .profiles(solo, ironman));
        verify(alerter).alert(contains("&f1x ELYTRA &7from &fbob"));

        UUID carol = UUID.randomUUID();
        service.record(Trade.between(carol, "carol", alice, "alice", "trade").coins(9, 0).profiles(null, ironman));
        verify(alerter).alert(contains("&f$9.00 &7from &fcarol"));

        UUID dave = UUID.randomUUID();
        service.recordPurchase(alice, "alice", dave, "dave", "auction", 3, List.of(), "1x SWORD", ironman, null);
        verify(alerter).alert(contains("&f1x SWORD &7from &fdave"));
    }

    @Test
    void theirOwnOtherProfileIsAnnouncedForIronmanAndNeverCounted() {
        String solo = on(alice, "solo");
        String ironman = on(alice, "ironman");
        service.record(paid(alice, ironman, alice, solo, 500));
        verify(alerter).alert(contains("$500.00 &7from another profile of their own"));

        service.record(paid(alice, solo, alice, ironman, 500));
        service.recordSaleIncome(paid(alice, solo, alice, ironman, 500), List.of());
        verify(alerter, times(1)).alert(anyString());
        verify(alerter, never()).flagged(anyString());
        assertEquals(3, ledger.recentRows(alice, 10).size());
        assertEquals(0.0, ledger.receivedSince(alice, null, 0), "nor by another server's totals");
        assertTrue(ledger.givers(alice, 0).isEmpty());
    }

    @Test
    void anItemBoughtFromTheirOwnOtherProfileIsKeptAndCountsForNothing() {
        config.set("detection.item-transfers.enabled", true);
        when(prices.worth(any())).thenReturn(new ItemWorth(1_000, 0));
        service.recordPurchase(alice, "alice", alice, "alice", "auction", 1, List.of(), "1x SWORD", "one", "two");
        List<Ledger.Row> rows = ledger.recentRows(alice, 10);
        assertEquals(2, rows.size());
        assertEquals(0.0, rows.get(0).event().amount());
        assertEquals("one", rows.get(0).event().profile());
        verify(alerter, never()).flagged(anyString());

        service.recordPurchase(alice, "alice", alice, "alice", "auction", 1, List.of(), "1x SWORD");
        assertEquals(2, ledger.recentRows(alice, 10).size(), "without profiles nobody bought anything");
    }

    @Test
    void sharedCoopBankMoneyIsShownNotFlagged() {
        on(alice, "coop");
        config.set("detection.young-incoming-transfer", 0);
        service.record(coopShare(60));
        verify(alerter, never()).alert(anyString());
        service.record(coopShare(60));
        service.record(coopShare(60));
        verify(alerter, times(1)).alert(contains("$120.00 &7out of a coop bank that &ffrom"));
        verify(alerter, never()).flagged(anyString());
        assertEquals(180.0, ledger.pairTotals(alice, bob).get(alice)[1], "staff still see all of it");
        assertEquals(0.0, ledger.receivedSince(alice, bob, 0));

        service.record(paid(alice, null, bob, null, 40));
        verify(alerter, never()).flagged(anyString());
        service.record(paid(alice, null, bob, null, 60));
        verify(alerter, times(3)).flagged(anyString()); // velocity, and collusion for both, from the 100 alone
    }

    @Test
    void whatAFormerMemberLeftBehindStillCounts() {
        on(alice, "coop");
        service.record(money("bank", "coop-claimed", alice, null, bob, null, 500));
        verify(alerter).flagged(contains("New account received"));
    }

    @Test
    void sharedCoopMoneyIsNoPaymentForItemsGoingBackAndForth() {
        on(alice, "coop");
        config.set("detection.counterparty.threshold", 0);
        config.set("detection.young-incoming-transfer", 0);
        service.record(coopShare(500));
        service.record(Trade.between(alice, "to", bob, "from", "trade").profiles(null, null));
        for (UUID[] way : new UUID[][]{{alice, bob}, {bob, alice}}) {
            service.record(ItemTransfer.of(way[0], "x", way[1], "y", "trade", null).description("1x ELYTRA"));
        }
        service.record(Trade.between(alice, "to", bob, "from", "trade"));
        verify(alerter, never()).alert(anyString());
    }

    @Test
    void withoutRoyalSkyblockEverythingIsAsBefore() {
        skyblock.setState(Skyblock.State.ABSENT);
        assertNull(profiles.active(alice));
        assertTrue(profiles.of(Set.of(alice)).isEmpty());
        service.record(paid(alice, "some-profile", bob, null, 5));
        verify(alerter, never()).alert(anyString());

        service.record(coopShare(500));
        assertEquals(505.0, ledger.receivedSince(alice, null, 0));
        assertNull(ledger.recentRows(alice, 1).get(0).event().note());
        verify(alerter, times(4)).flagged(anyString()); // young, velocity and both sides of collusion

        UUID carol = UUID.randomUUID();
        service.record(paid(carol, null, carol, null, 500));
        assertTrue(ledger.isFlaggedFast(carol));
    }

    @Test
    void profilesAreNamedWhileTheyCanBeRead() {
        String solo = on(alice, "solo");
        assertEquals("solo", profiles.of(Set.of(alice, bob)).get(solo).gamemode());
        skyblock.setUnreadable(true);
        assertTrue(profiles.of(Set.of(alice, bob)).isEmpty());
    }
}
