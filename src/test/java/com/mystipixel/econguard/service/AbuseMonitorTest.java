package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.message.TestMessages;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.Statistic;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// flag dedup against a real SQLite ledger, with Bukkit's scheduler running tasks inline
class AbuseMonitorTest {
    @TempDir
    Path folder;

    private final UUID alt = UUID.randomUUID();
    private final UUID payer = UUID.randomUUID();
    private JavaPlugin plugin;
    private YamlConfiguration config;
    private Ledger ledger;
    private Alerter alerter;
    private MessageManager messages;
    private AbuseMonitor monitor;
    private MockedStatic<Bukkit> bukkit;
    private BukkitScheduler scheduler;
    private final org.bukkit.plugin.PluginManager events = mock(org.bukkit.plugin.PluginManager.class);
    private final PretendSkyblock skyblock = new PretendSkyblock(Skyblock.State.ABSENT);
    private SkyblockProfiles profiles;
    private final MutableClock clock = new MutableClock();

    @BeforeEach
    void setUp() {
        config = new YamlConfiguration();
        config.set("detection.large-transaction", 0);
        config.set("detection.young-incoming-transfer", 100.0);
        config.set("detection.velocity.threshold", 0);
        config.set("detection.counterparty.threshold", 0);
        plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        when(plugin.isEnabled()).thenReturn(true);
        Server server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(events);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(inline());
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(inline());

        bukkit = mockStatic(Bukkit.class);
        Player online = mock(Player.class);
        when(online.getFirstPlayed()).thenReturn(System.currentTimeMillis());
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(online);

        profiles = new SkyblockProfiles(plugin, skyblock);
        ledger = new Ledger(plugin);
        assertTrue(ledger.connect());
        alerter = mock(Alerter.class);
        messages = TestMessages.bundled(folder.resolve("messages").toFile());
        monitor = new AbuseMonitor(plugin, ledger, alerter, messages, profiles, clock);
    }

    @AfterEach
    void tearDown() {
        ledger.close();
        bukkit.close();
    }

    private static org.mockito.stubbing.Answer<BukkitTask> inline() {
        return invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return mock(BukkitTask.class);
        };
    }

    private MoneyEvent transfer(double amount) {
        return MoneyEvent.builder(alt, "alt").source("bank").action("transfer-received")
                .amount(amount).incoming(true).counterparty(payer, "payer").build();
    }

    @Test
    void aClearedPlayerCanBeFlaggedAgain() {
        monitor.analyze(transfer(500));
        assertTrue(ledger.isFlaggedFast(alt));
        assertTrue(ledger.clearFlag(alt));

        monitor.analyze(transfer(500));

        assertTrue(ledger.isFlaggedFast(alt));
        verify(alerter, times(2)).flagged(contains("FLAGGED"));
    }

    @Test
    void clearingAVelocityFlagStartsTheWindowOver() {
        clock.set(Instant.now());
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 250.0);
        monitor.analyze(transfer(300));
        assertTrue(ledger.isFlaggedFast(alt, "velocity"));
        assertTrue(ledger.clearFlag(alt, "staff"));

        clock.advanceSeconds(60);
        monitor.analyze(transfer(1));
        assertFalse(ledger.isFlaggedFast(alt), "the reviewed 300 no longer counts");

        clock.advanceSeconds(60);
        monitor.analyze(transfer(260));
        assertTrue(ledger.isFlaggedFast(alt, "velocity"), "new money past the threshold flags again");
    }

    @Test
    void clearingEitherSideOfACollusionFlagStartsThePairOver() {
        clock.set(Instant.now());
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.counterparty.threshold", 450.0);
        monitor.analyze(transfer(500));
        assertTrue(ledger.isFlaggedFast(payer, "collusion"));
        assertTrue(ledger.clearFlag(payer, "staff"));

        clock.advanceSeconds(1);
        monitor.analyze(transfer(10));
        assertFalse(ledger.isFlaggedFast(payer), "the payer is not flagged again by the old 500");
    }

    @Test
    void clearingTheReceiverOfACollusionFlagStartsThePairOver() {
        clock.set(Instant.now());
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.counterparty.threshold", 450.0);
        monitor.analyze(transfer(500));
        assertTrue(ledger.clearFlag(alt, "staff"));
        assertTrue(ledger.clearFlag(payer, "staff"));

        clock.advanceSeconds(1);
        monitor.analyze(transfer(10));
        assertFalse(ledger.isFlaggedFast(alt));
        assertFalse(ledger.isFlaggedFast(payer));
    }

    @Test
    void clearingEveryFlagStartsEveryWindowOver() {
        clock.set(Instant.now());
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 250.0);
        monitor.analyze(transfer(300));
        ledger.clearFlags("staff");
        assertTrue(ledger.clearedAt(alt) > 0);

        clock.advanceSeconds(1);
        monitor.analyze(transfer(1));
        assertFalse(ledger.isFlaggedFast(alt));
    }

    @Test
    void aFlagSaveThatLandsAfterAClearIsDropped() {
        clock.set(Instant.now());
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 250.0);
        monitor.analyze(transfer(100));
        ledger.saveFlag(new Flag(alt, "alt", "manual", "seed", 1));
        List<Runnable> saves = new java.util.ArrayList<>();
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
            saves.add(invocation.getArgument(1));
            return mock(BukkitTask.class);
        });
        monitor.analyze(transfer(200));
        assertEquals(1, saves.size(), "the velocity save is in flight");
        assertTrue(ledger.clearFlag(alt, "staff"));
        saves.forEach(Runnable::run);
        assertFalse(ledger.isFlaggedFast(alt), "the in-flight save does not put the flag back");
    }

    @Test
    void aClearIsKeptWithWhoClearedIt() throws Exception {
        monitor.analyze(transfer(500));
        assertTrue(ledger.clearFlag(alt, "Moderator"));
        assertTrue(ledger.clearedAt(alt) > 0);
        try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("econguard.db"));
             var st = c.prepareStatement("SELECT type, cleared_by, raised_at FROM econguard_flag_history WHERE uuid = ?")) {
            st.setString(1, alt.toString());
            var rs = st.executeQuery();
            assertTrue(rs.next());
            assertEquals("young-incoming", rs.getString(1));
            assertEquals("Moderator", rs.getString(2));
            assertTrue(rs.getLong(3) > 0);
        }
    }

    @Test
    void flagAlertsShowTheSavedReasonInTheWordingUsedBefore() {
        config.set("detection.velocity.threshold", 400.0);
        config.set("detection.counterparty.threshold", 450.0);
        monitor.analyze(transfer(500));

        List<Flag> flags = ledger.getFlags();
        assertEquals(4, flags.size(), "young-incoming, velocity and collusion for both sides");
        for (Flag flag : flags) {
            verify(alerter).flagged("&4[EconGuard] FLAGGED &e" + flag.playerName() + " &7- " + flag.reason()
                    + ". &7Review: &f/econguard history " + flag.playerName());
        }
        assertTrue(flags.stream().anyMatch(f -> f.reason().equals("New account received $500.00 from payer via bank")));
        assertTrue(flags.stream().anyMatch(f -> f.reason().equals("New account gained $500.00 within 30m")));
        assertTrue(flags.stream().anyMatch(f -> f.reason().equals(
                "Received: $500.00 moved payer -> alt within 60m (possible collusion)")));
        assertTrue(flags.stream().anyMatch(f -> f.reason().equals(
                "Sent: $500.00 moved payer -> alt within 60m (possible collusion)")));
    }

    @Test
    void largeTransactionAlertKeepsItsWording() {
        config.set("detection.large-transaction", 100.0);
        monitor.analyze(transfer(500));

        verify(alerter).alert("&c[EconGuard] &ealt &7transfer-received &f$500.00 &7via bank &7(party: &fpayer&7)");
    }

    @Test
    void anExistingFlagIsNotRaisedTwice() {
        monitor.analyze(transfer(500));
        monitor.analyze(transfer(500));

        verify(alerter, times(1)).flagged(contains("FLAGGED"));
    }

    @Test
    void aPlayerCanHoldASecondFlagType() {
        config.set("detection.counterparty.threshold", 1000.0);
        monitor.analyze(transfer(500));
        monitor.analyze(transfer(600));

        assertTrue(ledger.isFlaggedFast(alt, "young-incoming"));
        assertTrue(ledger.isFlaggedFast(alt, "collusion"));
        assertEquals(2, ledger.getFlags().stream().filter(f -> f.player().equals(alt)).count());
    }

    @Test
    void aFailedSaveIsRetriedOnTheNextEvent() {
        Ledger failing = mock(Ledger.class);
        when(failing.saveFlag(any(), anyLong())).thenReturn(Ledger.FlagSave.FAILED, Ledger.FlagSave.CREATED);
        AbuseMonitor flaky = new AbuseMonitor(plugin, failing, alerter, messages, profiles);

        flaky.analyze(transfer(500));
        verify(alerter, never()).alert(anyString());
        flaky.analyze(transfer(500));

        verify(failing, times(2)).saveFlag(any(), anyLong());
        verify(alerter, times(1)).flagged(contains("FLAGGED"));
    }

    @Test
    void aFlagAnotherServerAlreadySavedIsNotAnnouncedAgain() {
        Ledger shared = mock(Ledger.class);
        when(shared.saveFlag(any(), anyLong())).thenReturn(Ledger.FlagSave.EXISTING);
        new AbuseMonitor(plugin, shared, alerter, messages, profiles).analyze(transfer(500));

        verify(shared).saveFlag(any(), anyLong());
        verify(alerter, never()).flagged(contains("FLAGGED"));
    }

    @Test
    void onASharedDatabasePaymentsFromOtherServersCountTowardsVelocity() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 1000.0);
        Ledger shared = mock(Ledger.class);
        when(shared.shared()).thenReturn(true);
        when(shared.saveFlag(any(), anyLong())).thenReturn(Ledger.FlagSave.CREATED);
        // 500 here, 700 recorded on another server
        when(shared.receivedSince(eq(alt), eq(null), org.mockito.ArgumentMatchers.anyLong())).thenReturn(1200.0);
        new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock).analyze(transfer(500));

        verify(shared).saveFlag(org.mockito.ArgumentMatchers.argThat(f -> f.type().equals("velocity")
                && f.reason().startsWith("New account gained $1") && f.reason().endsWith("200.00 within 30m")), anyLong());
    }

    @Test
    void onOneServerOnlyItsOwnWindowCounts() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 1000.0);
        Ledger single = mock(Ledger.class);
        new AbuseMonitor(plugin, single, alerter, messages, profiles, clock).analyze(transfer(500));

        verify(single, never()).receivedSince(any(), any(), org.mockito.ArgumentMatchers.anyLong());
        verify(single, never()).saveFlag(any(), anyLong());
    }

    @Test
    void anOldOneFlagPerPlayerTableIsMigrated() throws Exception {
        ledger.close();
        Path db = folder.resolve("econguard.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            // an install from before the schema version table
            st.executeUpdate("DROP TABLE econguard_schema_version");
            st.executeUpdate("DROP TABLE econguard_flags");
            st.executeUpdate("CREATE TABLE econguard_flags (uuid TEXT PRIMARY KEY, username TEXT, type TEXT NOT NULL,"
                    + " reason TEXT NOT NULL, created_at INTEGER NOT NULL)");
            st.executeUpdate("INSERT INTO econguard_flags VALUES ('" + alt + "', 'alt', 'velocity', 'old', 1)");
        }
        ledger = new Ledger(plugin);
        assertTrue(ledger.connect());

        assertTrue(ledger.isFlaggedFast(alt, "velocity"));
        assertFalse(ledger.isFlaggedFast(alt, "collusion"));
        monitor = new AbuseMonitor(plugin, ledger, alerter, messages, profiles, clock);
        monitor.analyze(transfer(500));
        assertEquals(2, ledger.getFlags().size());
    }

    @Test
    void velocityAddsUpAcrossSeparateEvents() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 1000.0);
        monitor.analyze(transfer(600));
        assertFalse(ledger.isFlaggedFast(alt));
        clock.advanceSeconds(10 * 60);

        monitor.analyze(transfer(600));

        assertTrue(ledger.isFlaggedFast(alt, "velocity"));
    }

    @Test
    void sweepEvictsWindowsOnlyOnceTheirSamplesAgeOut() throws Exception {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.velocity.threshold", 1000.0);
        config.set("detection.counterparty.threshold", 1000.0);
        monitor.analyze(transfer(100));

        clock.advanceSeconds(29 * 60);
        monitor.sweep();
        assertEquals(1, window(monitor, "velocityWindows").size());
        assertEquals(1, window(monitor, "pairWindows").size());

        clock.advanceSeconds(2 * 60);
        monitor.sweep();
        assertTrue(window(monitor, "velocityWindows").isEmpty());
        assertEquals(1, window(monitor, "pairWindows").size());

        clock.advanceSeconds(30 * 60);
        monitor.sweep();
        assertTrue(window(monitor, "pairWindows").isEmpty());
    }

    private <T extends OfflinePlayer> T account(Class<T> type, long daysOld, long hoursPlayed) {
        T player = mock(type);
        when(player.getUniqueId()).thenReturn(alt);
        when(player.getFirstPlayed()).thenReturn(clock.millis() - daysOld * 86_400_000L);
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn((int) (hoursPlayed * 3600 * 20));
        return player;
    }

    private void goOffline() {
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(null);
    }

    @Test
    void anOfflineAltWithLittlePlaytimeIsYoung() {
        OfflinePlayer offline = account(OfflinePlayer.class, 30, 1);
        goOffline();
        bukkit.when(() -> Bukkit.getOfflinePlayer(alt)).thenReturn(offline);

        monitor.analyze(transfer(500));

        assertTrue(ledger.isFlaggedFast(alt, "young-incoming"));
    }

    @Test
    void anOfflineVeteranWhoseAgeIsNotCachedIsNeverFlaggedYoung() {
        config.set("detection.many-payers.enabled", false); // it looks up the payer as well
        OfflinePlayer offline = account(OfflinePlayer.class, 30, 500);
        goOffline();
        bukkit.when(() -> Bukkit.getOfflinePlayer(alt)).thenReturn(offline);
        BukkitScheduler deferred = mock(BukkitScheduler.class);
        when(plugin.getServer().getScheduler()).thenReturn(deferred);
        java.util.List<Runnable> queued = new java.util.ArrayList<>();
        when(deferred.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return mock(BukkitTask.class);
        });

        monitor.analyze(transfer(500));
        monitor.analyze(transfer(500));
        bukkit.verify(() -> Bukkit.getOfflinePlayer(alt), never());
        assertEquals(1, queued.size(), "one age load off the main thread, and no guess before it lands");
        assertFalse(ledger.isFlaggedFast(alt));

        when(plugin.getServer().getScheduler()).thenReturn(scheduler);
        queued.forEach(Runnable::run);

        assertFalse(ledger.isFlaggedFast(alt));
        verify(alerter, never()).flagged(contains("FLAGGED"));
    }

    @Test
    void anOfflineAltIsFlaggedOnceItsAgeLands() {
        OfflinePlayer offline = account(OfflinePlayer.class, 30, 1);
        goOffline();
        bukkit.when(() -> Bukkit.getOfflinePlayer(alt)).thenReturn(offline);
        BukkitScheduler deferred = mock(BukkitScheduler.class);
        when(plugin.getServer().getScheduler()).thenReturn(deferred);
        java.util.List<Runnable> queued = new java.util.ArrayList<>();
        when(deferred.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return mock(BukkitTask.class);
        });

        monitor.analyze(transfer(500));
        assertFalse(ledger.isFlaggedFast(alt));

        when(plugin.getServer().getScheduler()).thenReturn(scheduler);
        queued.forEach(Runnable::run);

        assertTrue(ledger.isFlaggedFast(alt, "young-incoming"));
    }

    @Test
    void isYoungUsesTheSameRuleAsTheChecks() {
        config.set("young-account.max-age-days", 3);
        config.set("young-account.max-playtime-hours", 10);
        Player fresh = account(Player.class, 1, 500);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(fresh);
        assertTrue(monitor.isYoung(alt), "joined a day ago");

        Player grinder = account(Player.class, 30, 2);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(grinder);
        assertTrue(monitor.isYoung(alt), "old, but barely played");

        Player veteran = account(Player.class, 30, 500);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(veteran);
        assertFalse(monitor.isYoung(alt));
        assertFalse(monitor.isYoung(null));
    }

    @Test
    void isYoungNeverReadsTheDiskForAnUncachedOfflinePlayer() {
        OfflinePlayer offline = account(OfflinePlayer.class, 30, 1);
        goOffline();
        bukkit.when(() -> Bukkit.getOfflinePlayer(alt)).thenReturn(offline);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        BukkitScheduler deferred = mock(BukkitScheduler.class);
        when(plugin.getServer().getScheduler()).thenReturn(deferred);
        java.util.List<Runnable> queued = new java.util.ArrayList<>();
        when(deferred.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
            queued.add(invocation.getArgument(1));
            return mock(BukkitTask.class);
        });

        assertFalse(monitor.isYoung(alt), "not known yet");
        assertFalse(monitor.isYoung(alt));
        bukkit.verify(() -> Bukkit.getOfflinePlayer(alt), never());
        assertEquals(1, queued.size(), "one age load off the main thread");

        when(plugin.getServer().getScheduler()).thenReturn(scheduler);
        queued.forEach(Runnable::run);
        assertTrue(monitor.isYoung(alt), "cached once the load lands");
    }

    @Test
    void isYoungOffTheMainThreadStartsNoLoad() {
        goOffline();
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
        assertFalse(monitor.isYoung(alt));
        verify(scheduler, never()).runTaskAsynchronously(eq(plugin), any(Runnable.class));
    }

    @Test
    void quittingRemembersTheAccountAge() {
        Player leaving = account(Player.class, 30, 500);
        monitor.left(leaving);
        goOffline();

        monitor.analyze(transfer(500));

        bukkit.verify(() -> Bukkit.getOfflinePlayer(alt), never());
        assertFalse(ledger.isFlaggedFast(alt));
    }

    private MoneyEvent sent(double amount) {
        return MoneyEvent.builder(payer, "payer").source("bank").action("transfer-sent")
                .amount(amount).incoming(false).counterparty(alt, "alt").build();
    }

    @Test
    void aLargeTransferIsAnnouncedOnceForBothSides() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.large-transaction", 100.0);
        monitor.analyze(sent(500));
        monitor.analyze(transfer(480)); // the receiver's side, less a fee
        verify(alerter, times(1)).alert(anyString());

        monitor.analyze(sent(500));
        monitor.analyze(transfer(500));
        verify(alerter, times(2)).alert(anyString());
    }

    @Test
    void theSecondOfTwoLargePaymentsIsStillAnnounced() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.large-transaction", 100.0);
        monitor.analyze(transfer(500));
        monitor.analyze(transfer(500));
        verify(alerter, times(2)).alert(anyString());
        monitor.analyze(sent(400)); // less than the receiver got: another transfer
        verify(alerter, times(3)).alert(anyString());
        clock.advanceSeconds(11);
        monitor.analyze(transfer(400));
        verify(alerter, times(4)).alert(anyString());
    }

    @Test
    void aRefundedBidIsNoGain() {
        config.set("detection.velocity.threshold", 1000.0);
        MoneyEvent refund = MoneyEvent.builder(alt, "alt").source("auction").action("bid-refund")
                .amount(900).incoming(true).build();
        for (int i = 0; i < 5; i++) {
            monitor.analyze(refund);
        }
        assertFalse(ledger.isFlaggedFast(alt));
        MoneyEvent paid = MoneyEvent.builder(alt, "alt").source("auction").action("refund")
                .amount(1200).incoming(true).counterparty(payer, "payer").build();
        monitor.analyze(paid);
        assertTrue(ledger.isFlaggedFast(alt, "velocity"), "money from another player counts whatever it is called");
    }

    @Test
    void junkGivenBackDoesNotHideALargeTransfer() {
        config.set("detection.large-transaction", 10_000.0);
        monitor.paidWithUnpriced(alt, "alt", "payer", "trade", 0, 1);
        monitor.paidWithUnpriced(alt, "alt", "payer", "trade", 50, 1);
        verify(alerter, never()).alert(anyString());

        monitor.paidWithUnpriced(alt, "alt", "payer", "trade", 500, 1);
        verify(alerter, times(1)).alert(contains("$500.00 &7ahead of &fpayer"));

        Player veteran = account(Player.class, 30, 500);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(veteran);
        monitor.paidWithUnpriced(alt, "alt", "payer", "trade", 500, 1);
        verify(alerter, times(1)).alert(anyString());
        monitor.paidWithUnpriced(alt, "alt", "payer", "trade", 10_000, 1);
        verify(alerter, times(2)).alert(anyString());
        assertFalse(ledger.isFlaggedFast(alt), "an alert, never a flag");
    }

    @Test
    void aSourceCanHaveItsOwnLargeTransactionAmount() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.large-transaction", 100.0);
        config.set("detection.large-transaction-sources.Bank", 1000.0);
        monitor.analyze(transfer(500));
        verify(alerter, never()).alert(anyString());
        monitor.analyze(transfer(1000));
        verify(alerter, times(1)).alert(anyString());
        config.set("detection.large-transaction-sources.Bank", 0);
        monitor.analyze(transfer(5000));
        verify(alerter, times(1)).alert(anyString());
    }

    @Test
    void aCooldownKeepsLargeTransactionAlertsApart() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.large-transaction", 100.0);
        config.set("detection.large-transaction-cooldown-seconds", 60);
        monitor.analyze(transfer(500));
        monitor.analyze(transfer(500));
        verify(alerter, times(1)).alert(anyString());
        clock.advanceSeconds(60);
        monitor.sweep();
        monitor.analyze(transfer(500));
        verify(alerter, times(2)).alert(anyString());
    }

    @Test
    void aPayerOnCooldownDoesNotSilenceTheReceiver() {
        config.set("detection.young-incoming-transfer", 0);
        config.set("detection.large-transaction", 100.0);
        config.set("detection.large-transaction-cooldown-seconds", 60);
        monitor.analyze(MoneyEvent.builder(payer, "payer").source("shop").amount(500).build());
        monitor.analyze(sent(900));
        verify(alerter, times(1)).alert(anyString());
        monitor.analyze(transfer(900));
        verify(alerter, times(2)).alert(anyString());
    }

    // an offline account that joined so many days ago and played that long
    private UUID account(int daysAgo, int hoursPlayed) {
        UUID id = UUID.randomUUID();
        OfflinePlayer player = mock(OfflinePlayer.class);
        when(player.getFirstPlayed()).thenReturn(clock.millis() - daysAgo * 86_400_000L);
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn(hoursPlayed * 3600 * 20);
        bukkit.when(() -> Bukkit.getOfflinePlayer(id)).thenReturn(player);
        return id;
    }

    private void give(UUID from, UUID to, double amount) {
        MoneyEvent event = MoneyEvent.builder(to, "main").source("pay").action("pay").amount(amount).incoming(true)
                .counterparty(from, "from").build();
        ledger.record(event);
        monitor.analyze(event);
    }

    @Test
    void severalYoungAccountsPayingOnePlayerAreAnnouncedOnce() {
        config.set("detection.many-payers.payers", 3);
        config.set("detection.many-payers.threshold", 100.0);
        UUID main = account(400, 900);
        give(account(400, 900), main, 5_000);
        give(account(0, 1), main, 40);
        UUID second = account(0, 1);
        give(second, main, 40);
        give(second, main, 40);
        verify(alerter, never()).alert(anyString());
        give(account(0, 1), main, 40);
        verify(alerter, times(1)).alert(contains("$160.00 &7from &f3 &7new accounts"));
        give(account(0, 1), main, 40);
        verify(alerter, times(1)).alert(anyString());
        assertTrue(ledger.getFlags().isEmpty(), "an alert, never a flag");
    }

    @Test
    void anItemGoingBackAndForthWhileMoneyStaysIsAnnouncedOnce() {
        config.set("detection.returned-items.threshold", 100.0);
        UUID a = account(400, 900);
        UUID b = account(400, 900);
        items(a, b, "1x ELYTRA");
        money(a, b, 500);
        monitor.dealt(a, "ann", b, "bob");
        verify(alerter, never()).alert(anyString());
        items(b, a, "2x STONE, 1x ELYTRA");
        money(b, a, 450);
        monitor.dealt(b, "bob", a, "ann");
        verify(alerter, never()).alert(anyString());
        money(a, b, 60);
        monitor.dealt(b, "bob", a, "ann");
        monitor.dealt(a, "ann", b, "bob");
        verify(alerter, times(1)).alert(contains("&eann &7gained &f$110.00 &7from &fbob"));
    }

    // items from one player to another, and money received by one from the other
    private void items(UUID from, UUID to, String text) {
        EconGuardService.itemRows(com.mystipixel.econguard.api.ItemTransfer.of(from, "from", to, "to", "trade", null)
                        .description(text), null, 0)
                .forEach(row -> ledger.record(row, Ledger.ITEMS));
    }

    private void money(UUID to, UUID from, double amount) {
        ledger.record(MoneyEvent.builder(to, "to").source("auction").action("sale").amount(amount).incoming(true)
                .counterparty(from, "from").build());
    }

    @Test
    void itemTextIsComparedByKind() {
        assertEquals(java.util.Set.of("diamond", "elytra", "shulker_box", "stone"), PatternChecks.items(
                "12x DIAMOND, 1x ELYTRA \"Doom, 3x STICK\" {UNBREAKING 3}, 1x SHULKER_BOX [contains: 3x STONE, 2x DIAMOND]"));
        assertEquals(java.util.Set.of("dragon sword"), PatternChecks.items("Dragon Sword"));
        assertTrue(PatternChecks.items(null).isEmpty());
    }

    @Test
    void anAnnouncementIsMadeOncePerWindowAcrossServers() {
        assertTrue(ledger.claimAlert("k", 1_000, 500));
        assertFalse(ledger.claimAlert("k", 1_100, 600), "announced at 1000, inside the window");
        assertTrue(ledger.claimAlert("k", 2_000, 1_001));
        assertFalse(ledger.claimAlert("k", 2_000, 2_000));
    }

    @Test
    void aDealThatOnlyLooksFairByTheMarketPriceIsAnnounced() {
        config.set("detection.large-transaction", 100.0);
        UUID a = account(400, 900);
        monitor.movedPrice(a, "ann", "bob", "trade", 0, 99);
        monitor.movedPrice(a, "ann", "bob", "trade", 150, 200);
        verify(alerter, never()).alert(anyString());
        monitor.movedPrice(a, "ann", "bob", "trade", 0, 100);
        verify(alerter, times(1)).alert(contains("$100.00 &7ahead of &fbob"));
        assertTrue(ledger.getFlags().isEmpty());
    }

    @Test
    void aBazaarPriceIsHeldNearItsBase() {
        assertEquals(150.0, ItemPrices.near(1_000, 100, 0.5));
        assertEquals(50.0, ItemPrices.near(1, 100, 0.5));
        assertEquals(120.0, ItemPrices.near(120, 100, 0.5));
        assertEquals(100.0, ItemPrices.near(120, 100, 0));
        assertEquals(120.0, ItemPrices.near(120, Double.NaN, 0.5), "a RoyalBazaar without base prices");
        assertTrue(Double.isNaN(ItemPrices.near(0, 100, 0.5)));
    }

    @Test
    void raisingAndClearingAFlagFireEvents() {
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        monitor.analyze(transfer(500));
        EconGuardService service = new EconGuardService(plugin, ledger, monitor);
        assertTrue(service.clearFlag(alt, "Moderator", "bought a rank"));
        assertFalse(service.clearFlag(alt, "Moderator", null));

        var fired = org.mockito.ArgumentCaptor.forClass(org.bukkit.event.Event.class);
        verify(events, times(2)).callEvent(fired.capture());
        var raised = (com.mystipixel.econguard.api.EconGuardFlagEvent) fired.getAllValues().get(0);
        var cleared = (com.mystipixel.econguard.api.EconGuardFlagEvent) fired.getAllValues().get(1);
        assertEquals(com.mystipixel.econguard.api.EconGuardFlagEvent.Change.RAISED, raised.getChange());
        assertEquals(com.mystipixel.econguard.api.EconGuardFlagEvent.Change.CLEARED, cleared.getChange());
        assertEquals("young-incoming", cleared.getFlag().type());
        assertEquals("Moderator", cleared.getStaff());
        assertEquals("bought a rank", cleared.getNote());
    }

    private Ledger sharedLedger() {
        Ledger shared = mock(Ledger.class);
        when(shared.shared()).thenReturn(true);
        when(shared.saveFlag(any(), anyLong())).thenReturn(Ledger.FlagSave.CREATED);
        return shared;
    }

    @Test
    void aVeteranOfAnotherServerIsNotYoungHere() {
        Ledger shared = sharedLedger();
        when(shared.account(alt)).thenReturn(new Ledger.Account(clock.millis() - 90 * 86_400_000L, 200 * 3600L));
        Player newHere = account(Player.class, 0, 0);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(newHere);
        AbuseMonitor here = new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock);

        here.analyze(transfer(500));

        verify(shared, never()).saveFlag(any(), anyLong());
        assertFalse(here.isYoung(alt));
        here.analyze(transfer(500));
        verify(shared, times(1)).account(alt);
    }

    @Test
    void anAccountNewOnEveryServerIsYoungAndIsLookedUpAgainLater() {
        Ledger shared = sharedLedger();
        when(shared.account(alt)).thenReturn(new Ledger.Account(clock.millis() - 86_400_000L, 3600L));
        Player newHere = account(Player.class, 0, 0);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(newHere);
        AbuseMonitor here = new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock);

        here.analyze(transfer(500));
        verify(shared).saveFlag(any(), anyLong());
        here.analyze(transfer(500));
        verify(shared, times(1)).account(alt);
        clock.advanceSeconds(601);
        here.analyze(transfer(500));
        verify(shared, times(2)).account(alt);
    }

    @Test
    void whenTheOtherServersCannotBeReadThisServersViewDecides() {
        Ledger shared = sharedLedger();
        Player newHere = account(Player.class, 0, 0);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(newHere);
        AbuseMonitor here = new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock);
        here.analyze(transfer(500));
        verify(shared).saveFlag(any(), anyLong());
        clock.advanceSeconds(61);
        here.analyze(transfer(500));
        verify(shared, times(2)).account(alt);
    }

    @Test
    void aFailedSaveKeepsWhatWasKnownOfAVeteran() {
        Ledger shared = sharedLedger();
        when(shared.saveAccount(any(), anyLong(), anyLong(), anyLong()))
                .thenReturn(new Ledger.Account(clock.millis() - 90 * 86_400_000L, 200 * 3600L), (Ledger.Account) null);
        Player newHere = account(Player.class, 0, 0);
        bukkit.when(() -> Bukkit.getPlayer(alt)).thenReturn(newHere);
        AbuseMonitor here = new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock);
        here.joined(newHere);
        here.left(newHere);
        here.analyze(transfer(500));
        verify(shared, never()).saveFlag(any(), anyLong());
    }

    @Test
    void joiningAndLeavingSaveTheTimePlayed() {
        Ledger shared = sharedLedger();
        AbuseMonitor here = new AbuseMonitor(plugin, shared, alerter, messages, profiles, clock);
        Player player = account(Player.class, 1, 2);
        long first = player.getFirstPlayed();
        here.joined(player);
        verify(shared).saveAccount(alt, first, 2 * 3600L, 0L);
        clock.advanceSeconds(300);
        here.left(player);
        verify(shared).saveAccount(alt, first, 2 * 3600L, 300L);
    }

    @Test
    void colourCodesInANameShowAsTyped() {
        config.set("detection.large-transaction", 100.0);
        config.set("detection.young-incoming-transfer", 0);
        org.mockito.ArgumentCaptor<String> alert = org.mockito.ArgumentCaptor.forClass(String.class);
        monitor.analyze(MoneyEvent.builder(alt, "&kalt").source("shop").action("sell").amount(500).incoming(true).build());
        verify(alerter).alert(alert.capture());
        assertTrue(com.mystipixel.econguard.util.Text.color(alert.getValue()).contains("\u00A7e&kalt"), alert.getValue());
        assertTrue(com.mystipixel.econguard.util.Text.strip(alert.getValue()).contains("] &kalt sell"), alert.getValue());
    }

    private static Map<?, ?> window(AbuseMonitor monitor, String field) throws Exception {
        var declared = AbuseMonitor.class.getDeclaredField(field);
        declared.setAccessible(true);
        return (Map<?, ?>) declared.get(monitor);
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-10-10T12:00:00Z");

        void set(Instant instant) {
            now = instant;
        }

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
