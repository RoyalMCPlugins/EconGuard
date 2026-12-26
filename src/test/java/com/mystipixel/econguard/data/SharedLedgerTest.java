package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.util.logging.LogRecord;
import java.util.logging.Handler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Two ledgers on one database stand in for two servers. The SQLite cases share one file; the MySQL cases
 * run when EG_TEST_MYSQL_PORT is set (EG_TEST_MYSQL_USER and EG_TEST_MYSQL_PASSWORD default to root with
 * no password; the user needs CREATE DATABASE).
 */
class SharedLedgerTest {

    @TempDir
    Path dir;

    private final List<Ledger> opened = Collections.synchronizedList(new ArrayList<>());
    private final UUID alt = UUID.randomUUID();
    private final UUID payer = UUID.randomUUID();

    @AfterEach
    void close() {
        opened.forEach(Ledger::close);
    }

    @Test
    void aFlagIsCreatedOnceAndFoundExistingByTheNextServer() {
        Ledger a = sqlite("a");
        Ledger b = sqlite("b");
        assertEquals(Ledger.FlagSave.CREATED, a.saveFlag(flag("velocity", "first")));
        assertEquals(Ledger.FlagSave.EXISTING, b.saveFlag(flag("velocity", "second")));
        assertEquals("second", a.getFlags().get(0).reason(), "the existing flag takes the newer reason");
        assertTrue(b.isFlaggedFast(alt, "velocity"));
    }

    @Test
    void flagsRaisedAndClearedElsewhereArriveWithTheNextRefresh() {
        Ledger a = sqlite("a");
        Ledger b = sqlite("b");
        a.saveFlag(flag("collusion", "seen on a"));
        assertFalse(b.isFlaggedFast(alt));
        b.refreshFlags();
        assertTrue(b.isFlaggedFast(alt, "collusion"));

        assertTrue(a.clearFlag(alt));
        assertEquals(0, b.clearedAt(alt));
        b.refreshFlags();
        assertFalse(b.isFlaggedFast(alt));
        assertEquals(0, b.flaggedCount());
        assertTrue(b.clearedAt(alt) > 0, "the other server's detection windows start over too");
    }

    @Test
    void aFlagAnotherServerJustClearedStartsTheWindowsOverHereToo() {
        Ledger a = sqlite("a");
        Ledger b = sqlite("b");
        a.saveFlag(flag("velocity", "x"));
        b.refreshFlags();
        assertTrue(a.clearFlag(alt));
        assertFalse(b.clearFlag(alt));
        assertTrue(b.clearedAt(alt) > 0);

        Ledger c = sqlite("c");
        a.saveFlag(flag("velocity", "x"));
        a.clearFlags();
        c.clearFlags();
        assertTrue(c.clearedAt(alt) > 0);
    }

    @Test
    void aFlagRaisedBeforeAClearIsNotSavedAfterIt() {
        Ledger a = sqlite("a");
        Flag late = flag("collusion", "raised before the clear");
        long clearedBefore = a.clearedAt(alt);
        a.saveFlag(flag("velocity", "x"));
        a.clearFlag(alt);
        assertEquals(Ledger.FlagSave.CLEARED, a.saveFlag(late, clearedBefore));
        assertFalse(a.isFlaggedFast(alt));
        assertEquals(Ledger.FlagSave.CREATED, a.saveFlag(flag("collusion", "new money"), a.clearedAt(alt)));
    }

    @Test
    void readingAClosedLedgerAnswersEmpty() {
        Ledger a = sqlite("a");
        a.close();
        assertTrue(a.getFlags().isEmpty());
        assertTrue(a.recent(alt, 5).isEmpty());
        assertEquals(-1, a.countLedger());
    }

    @Test
    void paymentsRecordedOnEveryServerAddUp() {
        Ledger a = sqlite("a");
        Ledger b = sqlite("b");
        long since = Instant.now().getEpochSecond() - 60;
        a.record(payment(300, payer));
        b.record(payment(400, payer));
        b.record(payment(50, UUID.randomUUID()));
        a.flush();
        assertEquals(750.0, b.receivedSince(alt, null, since), 0.001);
        assertEquals(700.0, a.receivedSince(alt, payer, since), 0.001);
        assertEquals(0.0, a.receivedSince(payer, null, since), 0.001);
    }

    @Test
    void aSaleAddsOnlyThePartOfItsPriceThatCounts() {
        Ledger a = sqlite("a");
        Ledger b = sqlite("b");
        long since = Instant.now().getEpochSecond() - 60;
        a.record(payment(300, payer));
        a.record(MoneyEvent.builder(alt, "alt").source("auction").action("sale").amount(1_000_000).incoming(true)
                .counterparty(payer, "payer").note(CountedNote.encode(0, null)).build());
        a.record(MoneyEvent.builder(alt, "alt").source("auction").action("sale").amount(5_000).incoming(true)
                .counterparty(payer, "payer").note(CountedNote.encode(4_000, "listing 7")).build());
        a.flush();
        assertEquals(4_300.0, b.receivedSince(alt, payer, since), 0.001);
        assertEquals(1_000_000.0, b.recent(alt, 10).stream().mapToDouble(MoneyEvent::amount).max().orElse(0), 0.001,
                "the row still shows the coins that moved");
    }

    @Test
    void aNoteThatIsNotOursCountsTheWholeAmount() {
        assertEquals(500.0, CountedNote.counted(500, null));
        assertEquals(500.0, CountedNote.counted(500, "listing 7"));
        assertEquals(500.0, CountedNote.counted(500, "counted=abc"));
        assertEquals(500.0, CountedNote.counted(500, "counted=900.00"), "never more than the row");
        assertEquals(120.0, CountedNote.counted(500, "counted=120.00;listing 7"));
    }

    @Test
    void pruningKeepsTheNewestRowsPerPlayerOnEveryPass() {
        Ledger a = sqlite("a");
        UUID other = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            a.record(payment(i + 1, payer));
        }
        a.record(MoneyEvent.builder(other, "other").source("bank").action("deposit").amount(1).build());
        assertEquals(3, a.prune(2));
        assertEquals(List.of(5.0, 4.0), a.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
        for (int i = 6; i < 9; i++) {
            a.record(payment(i, payer));
        }
        assertEquals(3, a.prune(2), "a later pass covers the players with new rows");
        assertEquals(List.of(8.0, 7.0), a.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
        assertEquals(1, a.recent(other, 10).size());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlFlagsAndPaymentsAreShared() throws Exception {
        String database = freshDatabase();
        Ledger a = mysql("a", database);
        Ledger b = mysql("b", database);
        assertTrue(a.shared());

        assertEquals(Ledger.FlagSave.CREATED, a.saveFlag(flag("velocity", "on a")));
        assertEquals(Ledger.FlagSave.EXISTING, b.saveFlag(flag("velocity", "on b")));
        b.refreshFlags();
        assertTrue(b.isFlaggedFast(alt, "velocity"));
        assertTrue(b.clearFlag(alt));
        a.refreshFlags();
        assertFalse(a.isFlaggedFast(alt));

        long since = Instant.now().getEpochSecond() - 60;
        a.record(payment(1000, payer));
        b.record(payment(2000, payer));
        b.flush();
        assertEquals(3000.0, a.receivedSince(alt, payer, since), 0.001);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlOnlyOneServerPrunesAtATime() throws Exception {
        String database = freshDatabase();
        Ledger a = mysql("a", database);
        Ledger b = mysql("b", database);
        for (int i = 0; i < 5; i++) {
            a.record(payment(1, payer));
        }
        assertEquals(3, a.prune(2));
        b.record(payment(1, payer));
        assertEquals(0, b.prune(2), "a still holds the prune lease");
        b.flush();
        assertEquals(1, a.prune(2), "the holder may prune again");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlServersStartingTogetherMigrateOnce() throws Exception {
        String database = freshDatabase();
        java.util.concurrent.atomic.AtomicInteger migrations = new java.util.concurrent.atomic.AtomicInteger();
        java.util.logging.Handler counter = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getMessage().contains("schema migrated")) {
                    migrations.incrementAndGet();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String id = "s" + i;
            Logger.getLogger("econguard-test-" + id).addHandler(counter);
            threads.add(new Thread(() -> mysql(id, database)));
        }
        threads.forEach(Thread::start);
        for (Thread t : threads) {
            t.join();
        }
        assertEquals(4, opened.size());
        assertEquals(1, migrations.get(), "exactly one server ran the migration");
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT version FROM econguard_schema_version")) {
            assertTrue(rs.next());
            assertEquals(Ledger.SCHEMA_VERSION, rs.getInt(1));
        }
    }

    @Test
    void oneBadRowDoesNotCostTheRestOfItsBatch() throws Exception {
        Ledger a = sqlite("a");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("econguard.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TRIGGER reject_bad BEFORE INSERT ON econguard_ledger WHEN NEW.note = 'bad'"
                    + " BEGIN SELECT RAISE(ABORT, 'bad row'); END");
        }
        a.record(payment(1, payer));
        a.record(MoneyEvent.builder(alt, "alt").amount(2).note("bad").build());
        a.record(payment(3, payer));
        a.flush();
        assertEquals(List.of(3.0, 1.0), a.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
    }

    @Test
    void missingAndOverlongFieldsAreFittedToTheColumns() {
        Ledger a = sqlite("a");
        a.record(MoneyEvent.builder(alt, "alt").source(null).action(" ").item("x".repeat(400)).amount(5).build());
        a.record(MoneyEvent.builder(alt, "alt").amount(Double.NaN).build());
        a.flush();
        List<MoneyEvent> rows = a.recent(alt, 10);
        assertEquals(1, rows.size(), "the NaN amount is not recorded");
        assertEquals("other", rows.get(0).source());
        assertEquals("transaction", rows.get(0).action());
        assertEquals(255, rows.get(0).item().length());
    }

    @Test
    void itemRowsAreShownApartFromMoneyAndOnlyTheirCountedValueAddsUp() {
        Ledger a = sqlite("a");
        long since = Instant.now().getEpochSecond() - 60;
        a.record(payment(40, payer));
        a.record(MoneyEvent.builder(alt, "alt").source("trade").action("items").amount(0).incoming(true)
                .counterparty(payer, "payer").item("3x DIAMOND").build(), Ledger.ITEMS);
        a.record(MoneyEvent.builder(alt, "alt").source("trade").action("items").amount(900).incoming(true)
                .counterparty(payer, "payer").item("1x ELYTRA").build(), Ledger.ITEMS);

        List<Ledger.Row> rows = a.recentRows(alt, 10);
        assertEquals(3, rows.size());
        assertEquals(2, rows.stream().filter(Ledger.Row::items).count());
        assertEquals(2, a.pairRecentRows(alt, payer, 10).stream().filter(Ledger.Row::items).count());
        assertEquals(null, rows.get(0).worth(), "a row without a worth note was never valued");

        assertEquals(List.of(40.0), a.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
        assertEquals(1, a.pairRecent(alt, payer, 10).size());
        // the amount of an item row is the item value the checks count, so the shared totals include it
        assertEquals(940.0, a.receivedSince(alt, null, since), 0.001);
        assertEquals(940.0, a.receivedSince(alt, payer, since), 0.001);
        double[] total = a.pairTotals(alt, payer).get(alt);
        assertEquals(1.0, total[0], 0.001);
        assertEquals(40.0, total[1], 0.001);
    }

    @Test
    void aLedgerFromBeforeItemTransfersGainsTheKindColumnAndKeepsItsRows() throws Exception {
        // a version 1 database: the old ledger table and its recorded schema version
        Ledger old = sqlite("a");
        old.record(payment(12, payer));
        old.close();
        opened.remove(old);
        Path file = dir.resolve("econguard.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE econguard_ledger DROP COLUMN kind");
            try (ResultSet tables = c.getMetaData().getTables(null, null, "%", null)) {
                List<String> names = new ArrayList<>();
                while (tables.next()) {
                    names.add(tables.getString("TABLE_NAME"));
                }
                String versionTable = names.stream().filter(n -> n.toLowerCase().startsWith("econguard_schema")).findFirst()
                        .orElseThrow(() -> new AssertionError("no schema version table in " + names));
                assertEquals(1, st.executeUpdate("UPDATE " + versionTable + " SET version = 1"));
            }
            Ledger.addKindColumn(c);
            Ledger.addKindColumn(c); // a second run after a half-finished upgrade changes nothing
            st.executeUpdate("ALTER TABLE econguard_ledger DROP COLUMN kind");
        }

        Ledger upgraded = sqlite("a");
        List<Ledger.Row> rows = upgraded.recentRows(alt, 10);
        assertEquals(1, rows.size());
        assertFalse(rows.get(0).items(), "rows from before the upgrade are money");
        assertEquals(12.0, rows.get(0).event().amount(), 0.001);
    }

    // a version 5 database: the main tables without the econguard_ prefix
    private static void giveOldNames(Connection c) throws Exception {
        try (Statement st = c.createStatement()) {
            for (String table : List.of("ledger", "flags", "flag_history")) {
                st.executeUpdate("ALTER TABLE econguard_" + table + " RENAME TO " + table);
            }
            st.executeUpdate("UPDATE econguard_schema_version SET version = 5");
        }
    }

    private void fillForUpgrade(Ledger old) {
        old.record(payment(12, payer));
        old.saveFlag(flag("velocity", "kept"));
        old.saveFlag(new Flag(payer, "payer", "collusion", "cleared", 5));
        old.clear(payer, "Staff", "fine");
        old.close();
        opened.remove(old);
    }

    private void assertUpgraded(Ledger upgraded) {
        assertEquals(List.of(12.0), upgraded.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
        assertEquals("kept", upgraded.getFlags().get(0).reason());
        assertEquals("Staff", upgraded.clearedFlags(payer, 5).get(0).clearedBy());
        upgraded.record(payment(13, payer));
        assertEquals(2, upgraded.recent(alt, 10).size());
    }

    @Test
    void tablesWithoutThePrefixAreRenamedWithEverythingInThem() throws Exception {
        fillForUpgrade(sqlite("a"));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("econguard.db"))) {
            giveOldNames(c);
        }
        assertUpgraded(sqlite("a"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlTheOldTablesAreRenamedByOneOfTheServersStartingTogether() throws Exception {
        String database = freshDatabase();
        fillForUpgrade(mysql("a", database));
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password())) {
            giveOldNames(c);
        }
        List<Thread> threads = new ArrayList<>();
        for (String id : List.of("a", "b", "c")) {
            threads.add(new Thread(() -> mysql(id, database)));
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(3, opened.size());
        assertUpgraded(opened.get(0));
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password());
             ResultSet old = c.getMetaData().getTables(database, null, "ledger", null)) {
            assertFalse(old.next());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlAnotherPluginsTablesAreLeftAlone() throws Exception {
        String database = freshDatabase();
        fillForUpgrade(mysql("a", database));
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password());
             Statement st = c.createStatement()) {
            giveOldNames(c);
            st.executeUpdate("DROP TABLE flags");
            st.executeUpdate("CREATE TABLE flags (id INT PRIMARY KEY, country VARCHAR(32))");
            st.executeUpdate("INSERT INTO flags VALUES (1, 'NL')");
        }
        Ledger upgraded = mysql("a", database);
        assertEquals(1, upgraded.recent(alt, 10).size());
        assertTrue(upgraded.getFlags().isEmpty());
        assertEquals(Ledger.FlagSave.CREATED, upgraded.saveFlag(flag("velocity", "new")));
        assertTrue(upgraded.noteFlag(alt, "Staff", "works"), "the new table has every later column too");
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password());
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT country FROM flags")) {
            assertTrue(rs.next());
            assertEquals("NL", rs.getString(1));
        }
    }

    private void assertStatesWork(Ledger a, Ledger b) {
        a.saveFlag(flag("velocity", "x"));
        a.saveFlag(flag("collusion", "y"));
        assertTrue(a.markFlags(payer, FlagState.REVIEWING, "Ann", null).isEmpty(), "no flag to mark");
        assertEquals(FlagState.OPEN, a.markFlags(alt, FlagState.REVIEWING, "Ann", "looking").get(0).state());
        Ledger.NotedFlag before = b.markFlags(alt, FlagState.ABUSE, "Bob", null).get(0);
        assertEquals("Ann", before.stateBy());
        assertEquals("looking", b.notedFlags().get(0).note(), "a mark without a note keeps the last one");
        assertEquals("Ann", b.notedFlags().get(0).notedBy());
        a.refreshFlags();
        assertTrue(a.isFlaggedFast(alt), "a confirmed player stays flagged");
        assertEquals(1, a.flaggedCount());
        assertEquals(0, a.awaitingReview());

        assertEquals(2, a.clear(alt, "Cas", "banned").size());
        Ledger.ClearedFlag cleared = b.clearedFlags(alt, 5).get(0);
        assertEquals("abuse", cleared.outcome());
        assertEquals("Bob", cleared.outcomeBy());
        assertEquals("Cas", cleared.clearedBy());

        a.saveFlag(new Flag(payer, "payer", "velocity", "x", 5));
        assertEquals(1, a.awaitingReview());
        a.clear(payer, "Ann", null, Ledger.LEGIT);
        assertEquals("legit", a.clearedFlags(payer, 5).get(0).outcome());
        a.saveFlag(new Flag(payer, "payer", "collusion", "x", 5));
        a.clear(payer, "Ann", null);
        assertEquals(java.util.Map.of("abuse", 2L, "legit", 1L, "", 1L), a.outcomes());
    }

    @Test
    void flagsCarryAStateAndEndWithAnOutcome() {
        assertStatesWork(sqlite("a"), sqlite("b"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlFlagsCarryAStateAndEndWithAnOutcome() throws Exception {
        String database = freshDatabase();
        assertStatesWork(mysql("a", database), mysql("b", database));
    }

    @Test
    void historyRowsCarryTheirTime() {
        Ledger a = sqlite("a");
        long before = Instant.now().getEpochSecond();
        a.record(payment(1, payer));
        List<Ledger.Row> rows = a.recentRows(alt, 10);
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).time() >= before && rows.get(0).time() <= Instant.now().getEpochSecond());
    }

    @Test
    void separateSourcesKeepRowsOfTheirOwn() {
        Ledger a = sqlite("a");
        for (int i = 1; i <= 3; i++) {
            a.record(MoneyEvent.builder(alt, "alt").source("Pay").action("pay").amount(i).incoming(true).build());
        }
        for (int i = 11; i <= 16; i++) {
            a.record(MoneyEvent.builder(alt, "alt").source(i % 2 == 0 ? "bazaar" : "bank").amount(i).build());
        }
        assertEquals(5, a.prune(2, 0, List.of("pay", "trade")));
        assertEquals(List.of(16.0, 15.0, 3.0, 2.0), a.recent(alt, 20).stream().map(MoneyEvent::amount).toList());
        assertEquals(0, a.prune(0, 0, List.of("pay")), "0 keeps everything, whatever is counted apart");
        assertEquals(2, a.prune(2));
    }

    @Test
    void pruningSkipsFlaggedPlayers() {
        Ledger a = sqlite("a");
        for (int i = 0; i < 5; i++) {
            a.record(payment(i + 1, payer));
        }
        a.saveFlag(flag("velocity", "review me"));
        a.prune(2);
        assertEquals(5, a.recent(alt, 10).size(), "a flagged player's history is kept");
        a.clearFlag(alt);
        a.prune(2);
        assertEquals(2, a.recent(alt, 10).size());
    }

    @Test
    void closingWritesEveryQueuedRowNotJustOneBatch() {
        Ledger a = sqlite("a");
        for (int i = 0; i < 4500; i++) {
            a.record(payment(1, payer));
        }
        a.close();
        opened.remove(a);
        Ledger b = sqlite("b");
        assertEquals(4500, b.countLedger());
    }

    @Test
    void anAccountsAgeIsKeptAcrossServers() {
        accountAge(sqlite("a"), sqlite("b"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlAnAccountsAgeIsKeptAcrossServers() throws Exception {
        String database = freshDatabase();
        accountAge(mysql("a", database), mysql("b", database));
    }

    private void accountAge(Ledger a, Ledger b) {
        assertEquals(new Ledger.Account(0, 0), a.account(alt));
        assertEquals(new Ledger.Account(1_000, 7_200), a.saveAccount(alt, 1_000, 7_200, 0));
        // new on b, which knows a later first join and no playing time
        assertEquals(new Ledger.Account(1_000, 7_200), b.saveAccount(alt, 5_000, 0, 0));
        assertEquals(new Ledger.Account(1_000, 7_800), b.saveAccount(alt, 5_000, 600, 600));
        assertEquals(new Ledger.Account(1_000, 7_800), a.account(alt));
        assertEquals(new Ledger.Account(1_000, 9_000), a.saveAccount(alt, 0, 9_000, 60));
    }

    @Test
    void aBidRefundIsLeftOutOfWhatAPlayerReceived() {
        Ledger a = sqlite("a");
        long since = Instant.now().getEpochSecond() - 60;
        a.record(payment(40, payer));
        a.record(MoneyEvent.builder(alt, "alt").source("auction").action("bid-refund").amount(900).incoming(true).build());
        a.record(MoneyEvent.builder(alt, "alt").source("shop").action("sell").amount(5).incoming(true).build());
        assertEquals(45.0, a.receivedSince(alt, null, since), 0.001);
    }

    @Test
    void aMistypedStorageTypeIsAnErrorNotAPrivateSqliteLedger() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", "MYSLQ");
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("econguard-test"));
        assertFalse(new Ledger(plugin).connect());
        assertFalse(Files.exists(dir.resolve("econguard.db")));
    }

    @Test
    void notesStayWithTheFlagAndItsHistory() {
        notes(sqlite("a"));
    }

    private void notes(Ledger a) {
        assertFalse(a.noteFlag(alt, "Mod", "nobody flagged"));
        a.saveFlag(flag("velocity", "first"));
        assertTrue(a.noteFlag(alt, "Mod", "asked them"));
        a.saveFlag(flag("velocity", "again"));
        assertEquals("asked them", a.notedFlags().get(0).note());
        assertEquals("Mod", a.notedFlags().get(0).notedBy());
        assertEquals(1, a.clear(alt, "Admin", "sold a drop").size());
        a.saveFlag(new Flag(payer, "payer", "collusion", "x", 5));
        assertEquals(1, a.clearAll("Admin", null).size());

        assertEquals(2, a.clearedFlags(null, 10).size());
        Ledger.ClearedFlag cleared = a.clearedFlags(alt, 10).get(0);
        assertEquals("asked them; sold a drop", cleared.note());
        assertEquals("Admin", cleared.clearedBy());
        assertEquals("again", cleared.flag().reason());
    }

    @Test
    void theEconomyAddsUpEveryServersMoneyAndNoItems() {
        economy(sqlite("a"), sqlite("b"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlTheEconomyNotesAndDigestWorkToo() throws Exception {
        String database = freshDatabase();
        Ledger a = mysql("a", database);
        economy(a, mysql("b", database));
        notes(a);
    }

    private void economy(Ledger a, Ledger b) {
        java.time.LocalDate today = java.time.LocalDate.now();
        for (Ledger server : List.of(a, b)) {
            server.record(MoneyEvent.builder(alt, "alt").source("Bazaar").action("sell").amount(100).incoming(true).build());
            server.record(MoneyEvent.builder(alt, "alt").source("bazaar").action("buy").amount(30).incoming(false).build());
            server.record(payment(7, payer));
            server.record(payment(1000, payer), Ledger.ITEMS);
            server.flush();
            server.record(MoneyEvent.builder(alt, "alt").source("bazaar").action("sell").amount(50).incoming(true).build());
            server.flush();
        }
        List<EconomyTotals.Day> rows = a.economy(today.minusDays(1), today);
        assertEquals(3, rows.size());
        EconomyTotals.Day sell = rows.stream().filter(r -> r.action().equals("sell")).findFirst().orElseThrow();
        assertEquals(300.0, sell.in(), 0.001);
        assertEquals(4, sell.inCount());
        assertFalse(sell.transfer());
        EconomyTotals.Day paid = rows.stream().filter(EconomyTotals.Day::transfer).findFirst().orElseThrow();
        assertEquals(14.0, paid.in(), 0.001);
        assertTrue(a.economy(today.minusDays(9), today.minusDays(2)).isEmpty());

        assertFalse(b.digestSent(today));
        assertTrue(a.claimDigest(today));
        assertFalse(b.claimDigest(today));
        assertTrue(b.digestSent(today));
    }

    // the save waits on the row a clear on another server is deleting, then must notice that clear
    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlASaveWaitingForAClearIsDropped() throws Exception {
        String database = freshDatabase();
        Ledger a = mysql("a", database);
        a.saveFlag(flag("velocity", "x"));
        Flag again = flag("velocity", "from the same money");
        var result = new java.util.concurrent.atomic.AtomicReference<Ledger.FlagSave>();
        Thread save = new Thread(() -> result.set(a.saveFlag(again, 0)));
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password());
             Statement st = c.createStatement()) {
            c.setAutoCommit(false);
            st.executeUpdate("DELETE FROM econguard_flags");
            st.executeUpdate("INSERT INTO econguard_flag_history (uuid, type, cleared_at) VALUES ('" + alt + "', 'velocity', "
                    + again.timestamp() + ")");
            save.start();
            Thread.sleep(500);
            c.commit();
        }
        save.join(10_000);
        assertEquals(Ledger.FlagSave.CLEARED, result.get());
        assertTrue(a.getFlags().isEmpty());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void onMySqlServersWritingAtOnceLoseNothing() throws Exception {
        String database = freshDatabase();
        List<Ledger> servers = List.of(mysql("a", database), mysql("b", database), mysql("c", database));
        List<Thread> threads = new ArrayList<>();
        for (Ledger server : servers) {
            threads.add(new Thread(() -> {
                for (int i = 0; i < 40; i++) {
                    server.record(MoneyEvent.builder(alt, "alt").source("s" + i).action("sell").amount(2).incoming(true).build());
                    server.flush();
                }
            }));
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }
        java.time.LocalDate today = java.time.LocalDate.now();
        assertEquals(240.0, servers.get(0).economy(today.minusDays(1), today).stream()
                .mapToDouble(EconomyTotals.Day::in).sum(), 0.001);
        assertEquals(120, servers.get(0).countLedger());
    }

    @Test
    void aRowTheDatabaseRefusesIsNotInTheTotals() throws Exception {
        Ledger a = sqlite("a");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("econguard.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TRIGGER reject_bad BEFORE INSERT ON econguard_ledger WHEN NEW.note = 'bad'"
                    + " BEGIN SELECT RAISE(ABORT, 'bad row'); END");
        }
        a.record(payment(1, payer));
        a.record(MoneyEvent.builder(alt, "alt").source("bank").action("transfer-received").amount(2).incoming(true)
                .counterparty(payer, "payer").note("bad").build());
        a.record(payment(4, payer));
        a.flush();
        java.time.LocalDate today = java.time.LocalDate.now();
        assertEquals(5.0, a.economy(today.minusDays(1), today).get(0).in(), 0.001);
    }

    @Test
    void historyCanBeFilteredAndPaged() {
        Ledger a = sqlite("a");
        UUID other = UUID.randomUUID();
        for (int i = 1; i <= 5; i++) {
            a.record(payment(i * 10, i % 2 == 0 ? other : payer));
        }
        a.record(MoneyEvent.builder(alt, "alt").source("shop").action("sell").amount(99).incoming(true).build());
        assertEquals(List.of(50.0, 40.0), amounts(a, new HistoryFilter("BANK", 0, 0, null, null, 0), 2));
        assertEquals(List.of(30.0, 20.0), amounts(a, new HistoryFilter("bank", 0, 0, null, null, 2), 2));
        assertEquals(List.of(40.0, 20.0), amounts(a, new HistoryFilter(null, 0, 0, other, null, 0), 10));
        assertEquals(List.of(99.0, 50.0), amounts(a, new HistoryFilter(null, 0, 45, null, null, 0), 10));
        assertTrue(amounts(a, new HistoryFilter(null, Instant.now().getEpochSecond() + 60, 0, null, null, 0), 10).isEmpty());

        List<Ledger.Payer> payers = a.payers(alt, 0, 10);
        assertEquals(List.of(90.0, 60.0), payers.stream().map(Ledger.Payer::amount).toList());
        assertEquals(payer, payers.get(0).uuid());
        assertEquals(3, payers.get(0).count());
    }

    private MoneyEvent onProfiles(double amount, String own, String other) {
        return MoneyEvent.builder(alt, "alt").source("bank").action("x").amount(amount).incoming(true)
                .counterparty(payer, "payer").profiles(own, other).build();
    }

    private void profilesAreKeptAndFiltered(Ledger a) {
        a.record(payment(1, payer));
        a.record(onProfiles(2, "aaaa-1", "bbbb-1"));
        a.record(onProfiles(3, "aaaa-2", null));
        List<Ledger.Row> rows = a.recentRows(alt, 10);
        assertNull(rows.get(2).event().profile());
        assertEquals("aaaa-1", rows.get(1).event().profile());
        assertEquals("bbbb-1", rows.get(1).event().counterpartyProfile());
        assertEquals("aaaa-2", a.pairRecentRows(alt, payer, 1).get(0).event().profile());
        assertEquals("aaaa-2", a.exchanged(alt, payer, 0).get(0).event().profile());
        assertEquals(List.of(3.0, 2.0), amounts(a, onProfile(List.of("aaaa")), 10));
        assertEquals(List.of(2.0), amounts(a, onProfile(List.of("aaaa-1", "cccc")), 10));
        assertEquals(List.of(1.0), amounts(a, onProfile(List.of()), 10), "rows without a known profile");
    }

    private static HistoryFilter onProfile(List<String> starts) {
        return new HistoryFilter(null, 0, 0, null, starts, 0);
    }

    @Test
    void rowsKeepTheirProfiles() {
        profilesAreKeptAndFiltered(sqlite("a"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "\\d+")
    void onMySqlRowsKeepTheirProfiles() throws Exception {
        profilesAreKeptAndFiltered(mysql("a", freshDatabase()));
    }

    // a version 8 database: what 2026.52.1 leaves behind
    private static void withoutProfiles(Connection c) throws Exception {
        try (Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE econguard_ledger DROP COLUMN profile");
            st.executeUpdate("ALTER TABLE econguard_ledger DROP COLUMN counterparty_profile");
            st.executeUpdate("UPDATE econguard_schema_version SET version = 8");
        }
    }

    private void assertOldRowHasNoProfile(Ledger upgraded) {
        assertUpgraded(upgraded);
        assertNull(upgraded.recentRows(alt, 10).get(1).event().profile());
        upgraded.record(onProfiles(7, "new", null));
        assertEquals("new", upgraded.recentRows(alt, 1).get(0).event().profile());
    }

    @Test
    void aLedgerFromBeforeProfilesKeepsItsRowsAsUnknown() throws Exception {
        fillForUpgrade(sqlite("a"));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("econguard.db"))) {
            withoutProfiles(c);
        }
        assertOldRowHasNoProfile(sqlite("a"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "\\d+")
    void onMySqlALedgerFromBeforeProfilesKeepsItsRowsAsUnknown() throws Exception {
        String database = freshDatabase();
        fillForUpgrade(mysql("a", database));
        try (Connection c = DriverManager.getConnection(mysqlUrl(database), user(), password())) {
            withoutProfiles(c);
            try (Statement st = c.createStatement()) { // the server was killed between the two columns
                st.executeUpdate("ALTER TABLE econguard_ledger ADD COLUMN profile VARCHAR(64)");
            }
        }
        assertOldRowHasNoProfile(mysql("a", database));
    }

    private List<Double> amounts(Ledger ledger, HistoryFilter filter, int limit) {
        return ledger.recentRows(alt, limit, filter).stream().map(row -> row.event().amount()).toList();
    }

    @Test
    void rowsPastTheirAgeAreRemovedExceptAFlaggedPlayers() throws Exception {
        Ledger a = sqlite("a");
        a.record(payment(1, payer));
        a.record(MoneyEvent.builder(payer, "payer").source("bank").action("x").amount(2).build());
        a.flush();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("econguard.db"));
             Statement st = c.createStatement()) {
            st.executeUpdate("UPDATE econguard_ledger SET created_at = created_at - 864000");
        }
        a.record(payment(3, payer));
        a.saveFlag(new Flag(payer, "payer", "collusion", "x", 5));
        assertEquals(0, a.prune(0, 0));
        assertEquals(0, a.prune(0, 11));
        assertEquals(1, a.prune(0, 9));
        assertEquals(List.of(3.0), a.recent(alt, 10).stream().map(MoneyEvent::amount).toList());
        assertEquals(1, a.recent(payer, 10).size());
    }

    private Flag flag(String type, String reason) {
        return new Flag(alt, "alt", type, reason, Instant.now().getEpochSecond());
    }

    private MoneyEvent payment(double amount, UUID from) {
        return MoneyEvent.builder(alt, "alt").source("bank").action("transfer-received")
                .amount(amount).incoming(true).counterparty(from, "payer").build();
    }

    private Ledger sqlite(String serverId) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", "SQLITE");
        // relative to each server's own data folder, so both open the same file
        config.set("storage.sqlite-file", "../econguard.db");
        config.set("storage.server-id", serverId);
        return open(serverId, config);
    }

    private Ledger mysql(String serverId, String database) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", serverId.equals("b") ? "MariaDB" : "MYSQL"); // either name works
        config.set("storage.server-id", serverId);
        config.set("storage.mysql.host", "127.0.0.1");
        config.set("storage.mysql.port", Integer.parseInt(System.getenv("EG_TEST_MYSQL_PORT")));
        config.set("storage.mysql.database", database);
        config.set("storage.mysql.username", user());
        config.set("storage.mysql.password", password());
        config.set("storage.mysql.pool-size", 4);
        return open(serverId, config);
    }

    private Ledger open(String serverId, YamlConfiguration config) {
        try {
            Path folder = Files.createDirectories(dir.resolve(serverId));
            JavaPlugin plugin = mock(JavaPlugin.class);
            when(plugin.getConfig()).thenReturn(config);
            when(plugin.getDataFolder()).thenReturn(folder.toFile());
            when(plugin.getLogger()).thenReturn(Logger.getLogger("econguard-test-" + serverId));
            Ledger ledger = new Ledger(plugin);
            assertTrue(ledger.connect(), "ledger " + serverId + " connects");
            opened.add(ledger);
            return ledger;
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "\\d+")
    void aSecondServerWithTheSameIdIsReported() throws Exception {
        String database = freshDatabase();
        List<String> reports = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                if (entry.getMessage().contains("same server id")) {
                    reports.add(entry.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger("econguard-test-copied");
        logger.addHandler(handler);
        try {
            Ledger first = mysql("copied", database);
            first.checkServerId();
            Ledger other = mysql("other", database);
            other.checkServerId();
            first.checkServerId();
            assertTrue(reports.isEmpty());

            Ledger copy = mysql("copied", database);
            copy.checkServerId();
            first.checkServerId();
            assertEquals(1, reports.size(), reports.toString());
        } finally {
            logger.removeHandler(handler);
        }
    }

    private static String freshDatabase() throws Exception {
        String name = "sdb_egtest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(mysqlUrl(""), user(), password());
             Statement st = c.createStatement()) {
            st.executeUpdate("CREATE DATABASE " + name);
        }
        return name;
    }

    private static String mysqlUrl(String database) {
        return "jdbc:mysql://127.0.0.1:" + System.getenv("EG_TEST_MYSQL_PORT") + "/" + database
                + "?useSSL=false&allowPublicKeyRetrieval=true";
    }

    private static String user() {
        return System.getenv().getOrDefault("EG_TEST_MYSQL_USER", "root");
    }

    private static String password() {
        return System.getenv().getOrDefault("EG_TEST_MYSQL_PASSWORD", "");
    }
}
