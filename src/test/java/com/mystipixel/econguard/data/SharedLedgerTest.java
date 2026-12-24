package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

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
            st.execute("CREATE TRIGGER reject_bad BEFORE INSERT ON ledger WHEN NEW.note = 'bad'"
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
            st.executeUpdate("ALTER TABLE ledger DROP COLUMN kind");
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
            st.executeUpdate("ALTER TABLE ledger DROP COLUMN kind");
        }

        Ledger upgraded = sqlite("a");
        List<Ledger.Row> rows = upgraded.recentRows(alt, 10);
        assertEquals(1, rows.size());
        assertFalse(rows.get(0).items(), "rows from before the upgrade are money");
        assertEquals(12.0, rows.get(0).event().amount(), 0.001);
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
