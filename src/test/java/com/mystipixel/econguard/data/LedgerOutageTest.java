package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.MoneyEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The database going away while rows are queued. The outage is the ledger table being renamed by another
 * connection: every insert then fails with an error that is not about the row, as a lost connection does.
 */
class LedgerOutageTest {

    @TempDir
    Path dir;

    private final List<Ledger> opened = new ArrayList<>();
    private final UUID player = UUID.randomUUID();

    @AfterEach
    void close() {
        opened.forEach(Ledger::close);
    }

    @Test
    void rowsSurviveAnOutageThatOutlastsEveryRetry() throws Exception {
        Ledger ledger = open();
        ledger.record(payment(100));
        ledger.flush();

        takeDown();
        for (int i = 0; i < 5; i++) {
            ledger.record(payment(200 + i));
        }
        for (int i = 0; i < 10; i++) {
            ledger.flush();
        }
        assertEquals(5, ledger.queued(), "no row is dropped while the database is away");

        bringBack();
        ledger.flush();
        assertEquals(0, ledger.queued());
        assertEquals(6, ledger.recent(player, 10).size());
    }

    @Test
    void aLongOutageMovesRowsPastTheCapToTheFileAndBack() throws Exception {
        Ledger ledger = open();
        takeDown();
        for (int i = 0; i < Ledger.MAX_QUEUED + 500; i++) {
            ledger.record(payment(1));
        }
        ledger.flush();
        Path file = folder().resolve(PendingRows.FILE_NAME);
        assertTrue(Files.isRegularFile(file), "the overflow goes to the file");
        assertTrue(ledger.queued() <= Ledger.MAX_QUEUED);

        bringBack();
        for (int i = 0; i < 200 && (ledger.queued() > 0 || Files.exists(file)); i++) {
            ledger.flush();
        }
        assertEquals(0, ledger.queued());
        assertFalse(Files.exists(file));
        try (Connection c = raw(); Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ledger")) {
            rs.next();
            assertEquals(Ledger.MAX_QUEUED + 500, rs.getInt(1));
        }
    }

    @Test
    void rowsLeftAtShutdownAreWrittenOnTheNextStart() throws Exception {
        Ledger ledger = open();
        ledger.record(payment(100));
        ledger.flush();

        takeDown();
        ledger.record(payment(300));
        ledger.record(MoneyEvent.builder(player, "p").source("trade").action("items").amount(0).incoming(true)
                .counterparty(UUID.randomUUID(), "other").item("1x Dirt").note("worth=unpriced").build(), Ledger.ITEMS);
        ledger.close();
        opened.remove(ledger);
        assertTrue(Files.isRegularFile(folder().resolve(PendingRows.FILE_NAME)));

        bringBack();
        Ledger next = open();
        assertFalse(Files.exists(folder().resolve(PendingRows.FILE_NAME)), "the file is removed once loaded");
        List<Ledger.Row> rows = next.recentRows(player, 10);
        assertEquals(3, rows.size());
        assertEquals(1, rows.stream().filter(Ledger.Row::items).count(), "the row keeps its kind");
        assertTrue(Double.isNaN(rows.stream().filter(r -> r.event().amount() == 300).findFirst().orElseThrow()
                .event().balanceAfter()), "a missing balance stays missing");
    }

    @Test
    void aRowTheDatabaseRefusesIsStillDroppedAfterThreeTries() throws Exception {
        Ledger ledger = open();
        try (Connection c = raw(); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TRIGGER refuse_bad BEFORE INSERT ON ledger WHEN NEW.action = 'bad'"
                    + " BEGIN SELECT RAISE(ABORT, 'refused'); END");
        }
        ledger.record(MoneyEvent.builder(player, "p").source("bank").action("bad").amount(1).build());
        ledger.record(payment(5));
        for (int i = 0; i < 5; i++) {
            ledger.flush();
        }
        assertEquals(0, ledger.queued());
        assertEquals(1, ledger.recent(player, 10).size(), "the good row is saved, the refused one dropped");
    }

    @Test
    void aPendingFileRoundTripsEveryField() {
        UUID other = UUID.randomUUID();
        MoneyEvent event = MoneyEvent.builder(player, "p").source("auction").action("sale").amount(12.5)
                .incoming(false).counterparty(other, "o").item("Sword \"x\"\n").balanceAfter(99).note("n").build();
        PendingRows.Entry back = PendingRows.decode(PendingRows.encode(new PendingRows.Entry(event, 1234, 2, Ledger.ITEMS)));
        assertEquals(event, back.event());
        assertEquals(1234, back.time());
        assertEquals(2, back.attempts());
        assertEquals(Ledger.ITEMS, back.kind());
    }

    @Test
    void takeReadsInChunksAndSkipsACutOffLine() throws Exception {
        PendingRows rows = new PendingRows(dir);
        List<PendingRows.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            entries.add(new PendingRows.Entry(payment(i), i, 0, Ledger.MONEY));
        }
        rows.append(entries);
        Files.writeString(rows.file(), "{\"time\":", java.nio.file.StandardOpenOption.APPEND);

        int[] bad = new int[1];
        assertEquals(3, rows.take(3, bad).size());
        assertTrue(rows.exists());
        assertEquals(2, rows.take(3, bad).size());
        assertEquals(1, bad[0]);
        assertFalse(rows.exists());
    }

    private void takeDown() throws Exception {
        try (Connection c = raw(); Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE ledger RENAME TO ledger_away");
        }
    }

    private void bringBack() throws Exception {
        try (Connection c = raw(); Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE ledger_away RENAME TO ledger");
        }
    }

    private Connection raw() throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + folder().resolve("econguard.db"));
    }

    private Path folder() {
        return dir.resolve("server");
    }

    private MoneyEvent payment(double amount) {
        return MoneyEvent.builder(player, "p").source("pay").action("receive").amount(amount).incoming(true).build();
    }

    private Ledger open() throws Exception {
        Files.createDirectories(folder());
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", "SQLITE");
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(folder().toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("econguard-outage-test"));
        Ledger ledger = new Ledger(plugin);
        assertTrue(ledger.connect());
        opened.add(ledger);
        return ledger;
    }
}
