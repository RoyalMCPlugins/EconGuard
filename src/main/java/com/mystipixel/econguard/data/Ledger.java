package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Sources;
import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.Lease;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import com.mystipixel.royalcommon.storage.ServerId;
import com.mystipixel.royalcommon.storage.TxRunner;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import javax.sql.DataSource;

/**
 * Audit ledger and flag registry over one HikariCP pool, SQLite or MySQL. {@link #record} only enqueues;
 * a background {@link #flush} batches the inserts. The driver and pool come from Paper's library loader
 * (plugin.yml {@code libraries}); only royal-common is shaded.
 *
 * <p>Servers sharing a MySQL database share the ledger and the flags. Each server re-reads the flags
 * every {@code storage.refresh-seconds}, so a flag raised or cleared elsewhere reaches its trade checks.
 */
public final class Ledger {

    public enum Type { SQLITE, MYSQL }

    static final int SCHEMA_VERSION = 9;

    /** What a ledger row measures: money that moved, or items that changed hands. */
    public static final String MONEY = "money";
    public static final String ITEMS = "items";
    private static final String PRUNE_JOB = "prune";
    // longer than the daily period, so the server that pruned last keeps the job; another takes it over a day
    // after that server stops
    private static final Duration PRUNE_LEASE = Duration.ofHours(25);
    private static final int PRUNE_CHUNK = 1000;
    private static final long PRUNE_OVERLAP_SECONDS = 3600;

    private static final int FLUSH_BATCH_CAP = 2000;
    private static final int MYSQL_DEADLOCK = 1213;
    private static final int DEADLOCK_ATTEMPTS = 3;
    private static final String SQLITE_FLAGS_DDL = """
            CREATE TABLE IF NOT EXISTS %s (
                uuid TEXT NOT NULL,
                username TEXT,
                type TEXT NOT NULL,
                reason TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (uuid, type)
            )
            """;
    private static final String INSERT_SQL = """
            INSERT INTO econguard_ledger (uuid, username, source, action, amount, incoming,
                                counterparty, counterparty_name, item, balance_after, note, created_at, kind,
                                profile, counterparty_profile)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private record Queued(MoneyEvent event, long time, int attempts, String kind) {
    }

    // a row the database refused this many times is dropped, so one bad row can't block the queue forever.
    // Only refusals count: a lost connection, a lock wait or a busy database keeps every row queued.
    private static final int FLUSH_ATTEMPTS = 3;

    // rows held in memory while the database is away; past this they go to the pending file
    static final int MAX_QUEUED = 100_000;
    private static final long OUTAGE_WARNING_SECONDS = 60;

    private final JavaPlugin plugin;
    private final Queue<Queued> writeQueue = new ConcurrentLinkedQueue<>();
    // size of writeQueue: ConcurrentLinkedQueue.size() walks the whole queue
    private final java.util.concurrent.atomic.AtomicInteger queuedRows = new java.util.concurrent.atomic.AtomicInteger();
    private PendingRows pending;
    // set while flushes fail for reasons other than a bad row; guarded by flushLock
    private volatile long outageSince;
    private long lastOutageWarning;
    private long spilledDuringOutage;
    private final ReentrantLock flushLock = new ReentrantLock();

    // mirror of the flags table, so allowTrade is an O(1) lookup instead of a query inside another plugin's
    // transaction.
    // Replaced whole by refreshFlags; flagChanges counts local edits so a refresh never undoes one.
    private volatile java.util.Map<UUID, java.util.Map<String, FlagState>> flaggedCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong flagChanges = new java.util.concurrent.atomic.AtomicLong();

    private Type type;
    private Database database;
    // null while closed
    private volatile DataSource dataSource;
    private TxRunner db;
    private Lease lease;
    private DuplicateServerCheck duplicates;    // null on SQLite
    private String serverId;
    // epoch second the last prune pass covered from; 0 until the first (full) pass
    private volatile long prunedSince;
    private final java.util.Set<String> skippedFlagged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public Ledger(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean connect() {
        try {
            ConfigurationSection storage = plugin.getConfig().getConfigurationSection("storage");
            DatabaseSettings settings = DatabaseSettings.from(storage)
                    .poolName("EconGuard").sqliteFile("econguard.db").mysqlDatabase("econguard")
                    // an audit row lost to a power cut is worth less than a disk sync per flush
                    .sqliteSynchronous("NORMAL").build();
            this.type = settings.isMysql() ? Type.MYSQL : Type.SQLITE;

            // only a shared database tells servers apart; SQLite needs no id
            this.serverId = mysql()
                    ? ServerId.resolve(storage == null ? "" : storage.getString("server-id", ""), plugin.getDataFolder().toPath())
                    : "local";
            this.pending = new PendingRows(plugin.getDataFolder().toPath());
            this.database = Database.open(settings, plugin.getDataFolder(), plugin.getLogger());
            this.dataSource = database.dataSource();
            this.db = database.tx();
            migrate();
            this.lease = new Lease(db, "econguard", serverId);
            lease.createTable();
            loadFlagCache();
            if (mysql()) {
                duplicates = new DuplicateServerCheck(db, "econguard", serverId, plugin.getLogger());
                duplicates.createTable();
                plugin.getLogger().info("Sharing the ledger as server " + serverId + ".");
                File local = new File(plugin.getDataFolder(), storage == null ? "econguard.db"
                        : storage.getString("sqlite-file", "econguard.db"));
                if (settings.type().equals("mariadb") && local.isFile()) {
                    plugin.getLogger().warning("storage.type MARIADB used to be read as SQLITE. Flags and history from"
                            + " before are in " + local.getName() + "; set the type to SQLITE to go on using them.");
                }
            }
            return true;
        } catch (Exception exception) {
            plugin.getLogger().severe("EconGuard storage init failed: " + exception.getMessage());
            closeDatabase();
            return false;
        }
    }

    private boolean mysql() {
        return type == Type.MYSQL;
    }

    // Servers sharing a MySQL database that start together take turns here; the second finds nothing to do.
    // Installs from before the version table start at 0 and run every step, each safe on existing tables.
    private void migrate() throws SQLException {
        int before = new SchemaVersion(db, "econguard").ensure(SCHEMA_VERSION, (connection, dialect, from, to) -> {
            if (from < 6) {
                takeOldNames(connection);
            }
            // every step checks what is there, so they all run: a table another plugin's took the name of
            // was never ours to upgrade and is created here
            createTables(connection);
            addKindColumn(connection);
            // rows from before keep them empty: which profile they were on is not known
            addColumn(connection, "econguard_ledger", "profile", "VARCHAR(64)");
            addColumn(connection, "econguard_ledger", "counterparty_profile", "VARCHAR(64)");
            createFlagHistory(connection);
            createAccounts(connection);
            addColumn(connection, "econguard_flags", "note", "VARCHAR(512)");
            addColumn(connection, "econguard_flags", "noted_by", "VARCHAR(64)");
            addColumn(connection, "econguard_flags", "state", "VARCHAR(16)");
            addColumn(connection, "econguard_flags", "state_by", "VARCHAR(64)");
            addColumn(connection, "econguard_flags", "state_at", "BIGINT");
            addColumn(connection, "econguard_flag_history", "outcome", "VARCHAR(16)");
            addColumn(connection, "econguard_flag_history", "outcome_by", "VARCHAR(64)");
            EconomyTotals.createTables(connection, mysql());
            LinkedAccounts.createTables(connection, mysql());
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS econguard_alerts (id VARCHAR(100) NOT NULL PRIMARY KEY,"
                        + " announced_at BIGINT NOT NULL)" + (mysql() ? " DEFAULT CHARSET=utf8mb4" : ""));
            }
            addTimeIndex(connection);
        });
        if (before < SCHEMA_VERSION) {
            plugin.getLogger().info("Database schema migrated from version " + before + " to " + SCHEMA_VERSION + ".");
        }
    }

    // columns the first version of each table had, to tell it from another plugin's table of that name
    private static final java.util.Map<String, List<String>> OLD_NAMES = new java.util.TreeMap<>(java.util.Map.of(
            "ledger", List.of("uuid", "username", "source", "action", "amount", "incoming", "counterparty",
                    "counterparty_name", "balance_after", "created_at"),
            "flags", List.of("uuid", "username", "type", "reason", "created_at"),
            "flag_history", List.of("uuid", "type", "raised_at", "cleared_at", "cleared_by")));

    // Before schema 6 the main tables had no prefix. One statement on MySQL, so they move together or not at
    // all; SQLite runs the migration in a transaction. A table that is not ours is left alone.
    private void takeOldNames(Connection connection) throws SQLException {
        List<String> ours = new ArrayList<>();
        for (java.util.Map.Entry<String, List<String>> old : OLD_NAMES.entrySet()) {
            String table = old.getKey();
            if (columns(connection, "econguard_" + table).isEmpty()) {
                java.util.Set<String> found = columns(connection, table);
                if (found.containsAll(old.getValue())) {
                    ours.add(table);
                } else if (!found.isEmpty()) {
                    plugin.getLogger().warning("The table " + table + " in this database belongs to another plugin."
                            + " It is left alone and EconGuard starts a new econguard_" + table + ".");
                }
            }
        }
        if (ours.isEmpty()) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            if (mysql()) {
                statement.executeUpdate("RENAME TABLE " + String.join(", ",
                        ours.stream().map(table -> "`" + table + "` TO econguard_" + table).toList()));
            } else {
                for (String table : ours) {
                    statement.executeUpdate("ALTER TABLE " + table + " RENAME TO econguard_" + table);
                }
            }
        } catch (SQLException exception) {
            throw new SQLException("The tables " + String.join(", ", ours) + " could not be renamed to start with"
                    + " econguard_. On MySQL the user needs the ALTER, DROP, CREATE and INSERT rights: "
                    + exception.getMessage(), exception);
        }
        plugin.getLogger().info("Renamed the tables " + String.join(", ", ours) + " to start with econguard_.");
    }

    // lower case; empty when there is no such table
    private java.util.Set<String> columns(Connection connection, String table) throws SQLException {
        java.util.Set<String> names = new java.util.HashSet<>();
        try (ResultSet rs = connection.getMetaData().getColumns(connection.getCatalog(), null, table, null)) {
            while (rs.next()) {
                // the name is a pattern here, in which _ matches any character
                if (table.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                    names.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
        }
        return names;
    }

    // Rows written before item transfers existed are all money. Safe to run again after a half-finished upgrade.
    static void addKindColumn(Connection connection) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, "econguard_ledger", "kind")) {
            if (columns.next()) {
                return;
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE econguard_ledger ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'money'");
        }
    }

    // each step checks first, so a half-finished upgrade on MySQL (which commits every statement) can run again
    private static void addColumn(Connection connection, String table, String column, String type) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, table, column)) {
            if (columns.next()) {
                return;
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        }
    }

    // for the daily prune, which looks for rows by age alone
    private static void addTimeIndex(Connection connection) throws SQLException {
        try (ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, "econguard_ledger", false, true)) {
            while (indexes.next()) {
                if ("idx_ledger_created".equalsIgnoreCase(indexes.getString("INDEX_NAME"))) {
                    return;
                }
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE INDEX idx_ledger_created ON econguard_ledger(created_at)");
        }
    }

    // Every cleared flag, with when and by whom. The latest clear of a player is also where the detection
    // windows start again, on every server, so a cleared player is not re-flagged by the money that was
    // already looked at.
    private void createFlagHistory(Connection connection) throws SQLException {
        String ddl = mysql() ? """
                CREATE TABLE IF NOT EXISTS econguard_flag_history (
                    id BIGINT PRIMARY KEY AUTO_INCREMENT,
                    uuid VARCHAR(36) NOT NULL,
                    username VARCHAR(32),
                    type VARCHAR(64) NOT NULL,
                    reason VARCHAR(512),
                    raised_at BIGINT,
                    cleared_at BIGINT NOT NULL,
                    cleared_by VARCHAR(64),
                    note VARCHAR(512),
                    KEY idx_flag_history_uuid (uuid, cleared_at),
                    KEY idx_flag_history_cleared (cleared_at)
                ) DEFAULT CHARSET=utf8mb4
                """ : """
                CREATE TABLE IF NOT EXISTS econguard_flag_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    uuid TEXT NOT NULL,
                    username TEXT,
                    type TEXT NOT NULL,
                    reason TEXT,
                    raised_at INTEGER,
                    cleared_at INTEGER NOT NULL,
                    cleared_by TEXT,
                    note TEXT
                )
                """;
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(ddl);
            if (!mysql()) {
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_flag_history_uuid ON econguard_flag_history(uuid, cleared_at)");
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_flag_history_cleared ON econguard_flag_history(cleared_at)");
            }
        }
    }

    // How old each account is across every server sharing the database, for the young-account rule. The
    // name carries the plugin's, since a shared database often holds other plugins' tables.
    private void createAccounts(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS econguard_accounts (
                        uuid VARCHAR(36) NOT NULL PRIMARY KEY,
                        first_played BIGINT NOT NULL,
                        play_seconds BIGINT NOT NULL
                    )""");
        }
    }

    /** Whether several servers may be sharing this database. */
    public boolean shared() {
        return mysql();
    }

    /** Whether the database is not answering at the moment. */
    public boolean away() {
        return outageSince != 0;
    }

    /** An account across the servers sharing the database: epoch millis of the first join, 0 unknown. */
    public record Account(long firstPlayed, long playSeconds) {
    }

    /** What the servers sharing the database know of an account; null when it cannot be read. Blocks. */
    public Account account(UUID uuid) {
        if (dataSource == null || away()) {
            return null;
        }
        try (Connection connection = connection()) {
            Account account = readAccount(connection, uuid, "");
            return account == null ? new Account(0L, 0L) : account;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not read the account age of " + uuid + ": " + exception.getMessage());
            return null;
        }
    }

    /**
     * Adds what this server knows of an account and returns the result, or null when it could not be saved.
     * The first join is the earliest any server has seen. Playing time grows by {@code session}, the
     * seconds just played here, and is never less than {@code localSeconds}, this server's own total. It is not the
     * sum of every server's total: servers that sync statistics each report the same hours. Blocks.
     */
    public Account saveAccount(UUID uuid, long firstPlayed, long localSeconds, long session) {
        if (dataSource == null || away()) {
            return null;
        }
        try {
            return db.inTransaction(tx -> {
                Connection connection = tx.connection();
                try (PreparedStatement insert = connection.prepareStatement(tx.dialect().insertIgnore()
                        + " INTO econguard_accounts (uuid, first_played, play_seconds) VALUES (?, 0, 0)")) {
                    insert.setString(1, uuid.toString());
                    insert.executeUpdate();
                }
                Account known = readAccount(connection, uuid, tx.dialect().forUpdate());
                long first = known.firstPlayed() <= 0L ? Math.max(0L, firstPlayed)
                        : firstPlayed <= 0L ? known.firstPlayed() : Math.min(known.firstPlayed(), firstPlayed);
                Account merged = new Account(first,
                        Math.max(known.playSeconds() + Math.max(0L, session), localSeconds));
                if (!merged.equals(known)) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE econguard_accounts SET first_played = ?, play_seconds = ? WHERE uuid = ?")) {
                        update.setLong(1, merged.firstPlayed());
                        update.setLong(2, merged.playSeconds());
                        update.setString(3, uuid.toString());
                        update.executeUpdate();
                    }
                }
                return merged;
            });
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not save the account age of " + uuid + ": " + exception.getMessage());
            return null;
        }
    }

    private static Account readAccount(Connection connection, UUID uuid, String lock) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT first_played, play_seconds FROM econguard_accounts WHERE uuid = ?" + lock)) {
            select.setString(1, uuid.toString());
            try (ResultSet rs = select.executeQuery()) {
                return rs.next() ? new Account(rs.getLong(1), rs.getLong(2)) : null;
            }
        }
    }

    private void createTables(Connection connection) throws SQLException {
        String ledgerDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS econguard_ledger (
                    id BIGINT PRIMARY KEY AUTO_INCREMENT,
                    uuid VARCHAR(36) NOT NULL,
                    username VARCHAR(32),
                    source VARCHAR(32) NOT NULL,
                    action VARCHAR(64) NOT NULL,
                    amount DOUBLE NOT NULL,
                    incoming TINYINT NOT NULL,
                    counterparty VARCHAR(36),
                    counterparty_name VARCHAR(32),
                    item VARCHAR(255),
                    balance_after DOUBLE,
                    note VARCHAR(1024),
                    created_at BIGINT NOT NULL,
                    KEY idx_ledger_uuid_created (uuid, created_at)
                ) DEFAULT CHARSET=utf8mb4
                """ : """
                CREATE TABLE IF NOT EXISTS econguard_ledger (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    uuid TEXT NOT NULL,
                    username TEXT,
                    source TEXT NOT NULL,
                    action TEXT NOT NULL,
                    amount REAL NOT NULL,
                    incoming INTEGER NOT NULL,
                    counterparty TEXT,
                    counterparty_name TEXT,
                    item TEXT,
                    balance_after REAL,
                    note TEXT,
                    created_at INTEGER NOT NULL
                )
                """;

        String flagsDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS econguard_flags (
                    uuid VARCHAR(36) NOT NULL,
                    username VARCHAR(32),
                    type VARCHAR(64) NOT NULL,
                    reason VARCHAR(512) NOT NULL,
                    created_at BIGINT NOT NULL,
                    PRIMARY KEY (uuid, type)
                ) DEFAULT CHARSET=utf8mb4
                """ : SQLITE_FLAGS_DDL.formatted("econguard_flags");

        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(ledgerDdl);
            statement.executeUpdate(flagsDdl);
            if (!mysql()) {
                // MySQL declares the index inline (CREATE INDEX has no IF NOT EXISTS before 8.0.29).
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_ledger_uuid_created ON econguard_ledger(uuid, created_at DESC)");
            }
        }
        if (mysql()) {
            convertToUtf8mb4(connection, List.of("econguard_ledger", "econguard_flags"));
        }
        keyFlagsByType(connection);
    }

    // Tables from 2026.40.0 and earlier keyed flags by uuid alone, so a second flag type overwrote the first.
    // Runs inside the migration: one transaction on SQLite, under the migration lock on MySQL.
    private void keyFlagsByType(Connection connection) throws SQLException {
        {
            int keyColumns = 0;
            try (ResultSet keys = connection.getMetaData().getPrimaryKeys(
                    mysql() ? connection.getCatalog() : null, null, "econguard_flags")) {
                while (keys.next()) {
                    keyColumns++;
                }
            }
            if (keyColumns != 1) {
                return;
            }
            plugin.getLogger().info("Updating the flags table so a player can hold more than one flag type.");
            try (Statement statement = connection.createStatement()) {
                if (mysql()) {
                    statement.executeUpdate("ALTER TABLE econguard_flags DROP PRIMARY KEY, ADD PRIMARY KEY (uuid, type)");
                    return;
                }
                statement.executeUpdate(SQLITE_FLAGS_DDL.formatted("econguard_flags_by_type"));
                statement.executeUpdate("INSERT INTO econguard_flags_by_type (uuid, username, type, reason, created_at)"
                        + " SELECT uuid, username, type, reason, created_at FROM econguard_flags");
                statement.executeUpdate("DROP TABLE econguard_flags");
                statement.executeUpdate("ALTER TABLE econguard_flags_by_type RENAME TO econguard_flags");
            }
        }
    }

    // Older tables may use latin1/utf8mb3, where a 4-byte character fails its insert and rolls back the
    // whole batch. The conversion copies the table (slow on a big ledger, runs once); failure is not fatal.
    private void convertToUtf8mb4(Connection connection, List<String> tables) {
        String query = "SELECT TABLE_NAME, TABLE_COLLATION FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?";
        for (String table : tables) {
            try (PreparedStatement select = connection.prepareStatement(query)) {
                select.setString(1, table);
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        continue;
                    }
                    String collation = rows.getString("TABLE_COLLATION");
                    if (collation != null && collation.toLowerCase(Locale.ROOT).startsWith("utf8mb4")) {
                        continue;
                    }
                    plugin.getLogger().info("Converting the " + table + " table from " + collation
                            + " to utf8mb4 so item names with emoji can be recorded. This runs once.");
                }
                try (Statement alter = connection.createStatement()) {
                    alter.executeUpdate("ALTER TABLE " + table + " CONVERT TO CHARACTER SET utf8mb4");
                }
            } catch (SQLException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not convert the " + table + " table to utf8mb4;"
                        + " rows with emoji or other 4-byte characters may fail to save.", exception);
            }
        }
    }

    /** Enqueues an audit row. Thread-safe and non-blocking; the row is persisted by the next flush. */
    public void record(MoneyEvent event) {
        record(event, MONEY);
    }

    /** {@link #record(MoneyEvent)} for a row of the given kind ({@link #MONEY} or {@link #ITEMS}). */
    public void record(MoneyEvent event, String kind) {
        if (!Double.isFinite(event.amount())) {
            plugin.getLogger().warning("Ignored a ledger row for " + event.player() + " with amount "
                    + event.amount() + " from " + event.source() + "/" + event.action() + ".");
            return;
        }
        enqueue(new Queued(event, Instant.now().getEpochSecond(), 0, ITEMS.equals(kind) ? ITEMS : MONEY));
    }

    private void enqueue(Queued row) {
        writeQueue.add(row);
        queuedRows.incrementAndGet();
    }

    private Queued poll() {
        Queued row = writeQueue.poll();
        if (row != null) {
            queuedRows.decrementAndGet();
        }
        return row;
    }

    /** Rows waiting to be written, in memory. Rows in the pending file are not counted. */
    public int queued() {
        return queuedRows.get();
    }

    /** A ledger row with the epoch second it was recorded and what it measures. */
    public record Row(MoneyEvent event, long time, String kind) {
        /**
         * Items changing hands. {@code amount} is not money: it is the item value the checks count for the
         * receiver (0 for most rows), and the items' worth is in the note, see {@link #worth()}.
         */
        public boolean items() {
            return ITEMS.equals(kind);
        }

        /** What the items were worth when the row was written; null for money rows and unvalued history. */
        public ItemNote worth() {
            return items() ? ItemNote.parse(event.note()) : null;
        }
    }

    /**
     * Batches queued audit rows on a pooled connection. Runs on a background timer; while a flush is still
     * running (a slow or locked database) the next one returns at once instead of queueing up a thread.
     */
    public void flush() {
        if (!flushLock.tryLock()) {
            return;
        }
        try {
            flushQueued();
        } finally {
            flushLock.unlock();
        }
    }

    // Before a read: waits for rows queued or still being written, so the read sees them.
    private void flushBeforeRead() {
        if (outageSince != 0) {
            // the database is not answering: a flush would hold this thread for a connection timeout
            return;
        }
        if (writeQueue.isEmpty() && !flushLock.isLocked() && (pending == null || !pending.exists())) {
            return;
        }
        flushLock.lock();
        try {
            flushQueued();
        } finally {
            flushLock.unlock();
        }
    }

    // false when the database could not be reached, so close() stops instead of waiting out every retry
    private boolean flushQueued() {
        if (!writeQueued()) {
            return false;
        }
        if (queuedRows.get() == 0 && pending != null && pending.exists()) {
            // rows saved to the file by a shutdown or a long outage: one batch at a time, so a crash while
            // they are written loses at most that batch
            loadPending(FLUSH_BATCH_CAP);
            return writeQueued();
        }
        return true;
    }

    private boolean writeQueued() {
        if (dataSource == null) {
            return false;
        }
        List<Queued> batch = new ArrayList<>();
        Queued queued;
        while (batch.size() < FLUSH_BATCH_CAP && (queued = poll()) != null) {
            batch.add(queued);
        }
        if (batch.isEmpty()) {
            return true;
        }
        try (Connection connection = connection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                insertBatch(connection, batch);
                databaseBack();
            } catch (SQLException exception) {
                connection.rollback();
                if (!isDataError(exception)) {
                    // a lock wait, deadlock or busy database: the whole batch goes out with a later flush
                    keep(batch, "Could not flush " + batch.size() + " ledger rows: " + exception.getMessage());
                    return false;
                }
                // one bad row fails the whole batch; write them one by one so only that row is retried
                OneByOne result = insertOneByOne(connection, batch);
                if (!result.refused().isEmpty()) {
                    retryRefused(result.refused(), "The database refused " + result.refused().size() + " of "
                            + batch.size() + " ledger rows: " + exception.getMessage());
                }
                if (!result.unsent().isEmpty()) {
                    keep(result.unsent(), "Could not flush " + result.unsent().size() + " ledger rows: "
                            + exception.getMessage());
                    return false;
                }
                databaseBack();
            } finally {
                try {
                    connection.setAutoCommit(previousAutoCommit);
                } catch (SQLException ignored) {
                    // the connection is broken; the pool replaces it
                }
            }
        } catch (SQLException exception) {
            keep(batch, "Ledger flush connection error: " + exception.getMessage());
            return false;
        }
        return true;
    }

    private void insertBatch(Connection connection, List<Queued> batch) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
                for (Queued row : batch) {
                    bindInsert(statement, row.event(), row.time(), row.kind());
                    statement.addBatch();
                }
                statement.executeBatch();
                addToTotals(connection, batch);
                connection.commit();
                return;
            } catch (SQLException exception) {
                // two servers got in each other's way: nothing is wrong with the database, so go again at once
                if (exception.getErrorCode() != MYSQL_DEADLOCK || !mysql() || attempt == DEADLOCK_ATTEMPTS) {
                    throw exception;
                }
                connection.rollback();
            }
        }
    }

    // A value the database refuses (too long, bad number, constraint), as opposed to a lock or a lost connection.
    static boolean isDataError(SQLException exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                for (SQLException next = sql; next != null; next = next.getNextException()) {
                    String state = next.getSQLState();
                    if (state != null && (state.startsWith("22") || state.startsWith("23"))) {
                        return true;
                    }
                    int code = next.getErrorCode();
                    // MySQL: data too long, bad value, null in NOT NULL, out of range, bad date
                    if (code == 1406 || code == 1366 || code == 1048 || code == 1264 || code == 1292) {
                        return true;
                    }
                    // SQLite: SQLITE_CONSTRAINT and SQLITE_MISMATCH (SQLState is not set by the driver)
                    if (state == null && (code == 19 || code == 20)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private record OneByOne(List<Queued> refused, List<Queued> unsent) {
    }

    // The rows that were not saved: ones the database refused, and the rest once anything else goes wrong.
    private OneByOne insertOneByOne(Connection connection, List<Queued> batch) {
        List<Queued> failed = new ArrayList<>();
        int next = 0;
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            while (next < batch.size()) {
                Queued row = batch.get(next);
                try {
                    bindInsert(statement, row.event(), row.time(), row.kind());
                    statement.executeUpdate();
                    addToTotals(connection, List.of(row));
                    connection.commit();
                } catch (SQLException rowFailed) {
                    connection.rollback();
                    if (!isDataError(rowFailed)) {
                        break;
                    }
                    failed.add(row);
                }
                next++;
            }
        } catch (SQLException exception) {
            // prepare or close failed; rows already inserted stay inserted
        }
        return new OneByOne(failed, new ArrayList<>(batch.subList(next, batch.size())));
    }

    // in the transaction that writes the rows, so the totals always match what the ledger was given
    private void addToTotals(Connection connection, List<Queued> rows) throws SQLException {
        List<MoneyEvent> events = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        for (Queued row : rows) {
            if (!ITEMS.equals(row.kind())) {
                events.add(row.event());
                times.add(row.time());
            }
        }
        EconomyTotals.add(connection, mysql(), serverId, events, times);
    }

    // Rows the database refused (too long, bad value): retried a few times, then dropped with a warning.
    private void retryRefused(List<Queued> rows, String problem) {
        int kept = 0;
        for (Queued row : rows) {
            if (row.attempts() + 1 < FLUSH_ATTEMPTS) {
                enqueue(new Queued(row.event(), row.time(), row.attempts() + 1, row.kind()));
                kept++;
            } else {
                plugin.getLogger().warning("Dropped a ledger row the database refused " + FLUSH_ATTEMPTS + " times: "
                        + describe(row));
            }
        }
        plugin.getLogger().warning(problem + (kept == rows.size() ? "; retrying them."
                : "; " + (rows.size() - kept) + " of them were dropped after " + FLUSH_ATTEMPTS + " tries."));
    }

    // The database is away, locked or busy: every row stays, in memory up to MAX_QUEUED and then in the
    // pending file, and goes out once the database answers again. Warns once a minute, not once a second.
    private void keep(List<Queued> rows, String problem) {
        long now = Instant.now().getEpochSecond();
        boolean first = outageSince == 0;
        if (first) {
            outageSince = now;
        }
        rows.forEach(this::enqueue);
        // rows keep arriving while each flush waits out a connection timeout, so the cap is checked on the
        // whole queue, not only on the batch that failed
        int excess = queuedRows.get() - MAX_QUEUED;
        if (excess > 0 && pending != null) {
            List<Queued> spill = new ArrayList<>(excess);
            Queued row;
            while (spill.size() < excess && (row = poll()) != null) {
                spill.add(row);
            }
            try {
                pending.append(spill.stream().map(Ledger::entry).toList());
                spilledDuringOutage += spill.size();
            } catch (java.io.IOException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not save ledger rows to " + pending.file()
                        + "; keeping them in memory.", exception);
                spill.forEach(this::enqueue);
            }
        }
        String spillNote = spilledDuringOutage > 0
                ? " " + spilledDuringOutage + " rows were moved to " + PendingRows.FILE_NAME + "." : "";
        if (first || now - lastOutageWarning >= OUTAGE_WARNING_SECONDS) {
            lastOutageWarning = now;
            plugin.getLogger().warning(problem + ". " + queuedRows.get() + " ledger rows are waiting and will be"
                    + " written when the database answers again." + spillNote);
        }
    }

    private void databaseBack() {
        if (outageSince == 0) {
            return;
        }
        long seconds = Instant.now().getEpochSecond() - outageSince;
        plugin.getLogger().info("The ledger database answers again after " + seconds + " s; writing the "
                + queuedRows.get() + " rows that waited" + (pending != null && pending.exists()
                ? " and then the rows in " + PendingRows.FILE_NAME : "") + ".");
        outageSince = 0;
        lastOutageWarning = 0;
        spilledDuringOutage = 0;
    }

    // Rows saved to the pending file by the last shutdown or a long outage go back to the queue.
    // Called under flushLock, with the queue empty.
    private void loadPending(int limit) {
        try {
            int[] unreadable = new int[1];
            List<PendingRows.Entry> rows = pending.take(limit, unreadable);
            for (PendingRows.Entry row : rows) {
                enqueue(new Queued(row.event(), row.time(), row.attempts(), row.kind()));
            }
            if (unreadable[0] > 0) {
                plugin.getLogger().warning("Skipped " + unreadable[0] + " unreadable lines in " + pending.file() + ".");
            }
            if (!pending.exists()) {
                plugin.getLogger().info("Every ledger row from " + PendingRows.FILE_NAME + " has been loaded.");
            }
        } catch (java.io.IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not read " + pending.file()
                    + "; the rows in it stay there for a later try.", exception);
        }
    }

    private static PendingRows.Entry entry(Queued row) {
        return new PendingRows.Entry(row.event(), row.time(), row.attempts(), row.kind());
    }

    private static String describe(Queued row) {
        MoneyEvent event = row.event();
        return event.player() + " " + event.source() + "/" + event.action() + " " + event.amount()
                + " at " + row.time();
    }

    private void bindInsert(PreparedStatement statement, MoneyEvent event, long createdAt, String kind) throws SQLException {
        statement.setString(1, event.player().toString());
        statement.setString(2, fit(event.playerName(), 32));
        statement.setString(3, fit(event.source() == null || event.source().isBlank() ? Sources.OTHER : event.source(), 32));
        statement.setString(4, fit(event.action() == null || event.action().isBlank() ? "transaction" : event.action(), 64));
        statement.setDouble(5, event.amount());
        statement.setInt(6, event.incoming() ? 1 : 0);
        statement.setString(7, event.counterparty() == null ? null : event.counterparty().toString());
        statement.setString(8, fit(event.counterpartyName(), 32));
        statement.setString(9, fit(event.item(), 255));
        if (!Double.isFinite(event.balanceAfter())) {
            statement.setNull(10, java.sql.Types.DOUBLE);
        } else {
            statement.setDouble(10, event.balanceAfter());
        }
        statement.setString(11, fit(event.note(), 1024));
        statement.setLong(12, createdAt);
        statement.setString(13, kind);
        statement.setString(14, fit(event.profile(), 64));
        statement.setString(15, fit(event.counterpartyProfile(), 64));
    }

    // the MySQL column sizes; a longer value from a third-party caller would fail its insert
    static String fit(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = max;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    /** Recent money rows of a player, newest first. Item transfers are left out: they are not money events. */
    public List<MoneyEvent> recent(UUID uuid, int limit) {
        return rows(uuid, limit, true).stream().map(Row::event).toList();
    }

    /** {@link #recent} with the time of each row. */
    public List<Row> recentRows(UUID uuid, int limit) {
        return rows(uuid, limit, false);
    }

    private List<Row> rows(UUID uuid, int limit, boolean moneyOnly) {
        return rows(uuid, limit, moneyOnly, HistoryFilter.ALL);
    }

    /** {@link #recentRows} for the rows a filter lets through. */
    public List<Row> recentRows(UUID uuid, int limit, HistoryFilter filter) {
        return rows(uuid, limit, false, filter);
    }

    private List<Row> rows(UUID uuid, int limit, boolean moneyOnly, HistoryFilter filter) {
        flushBeforeRead(); // ensure just-enqueued rows are visible to history queries
        StringBuilder where = new StringBuilder(moneyOnly ? " AND kind = 'money'" : "");
        List<Object> values = new ArrayList<>(List.of(uuid.toString()));
        if (filter.source() != null) {
            where.append(" AND LOWER(source) = ?");
            values.add(filter.source().toLowerCase(Locale.ROOT));
        }
        if (filter.since() > 0) {
            where.append(" AND created_at >= ?");
            values.add(filter.since());
        }
        if (filter.min() > 0) {
            where.append(" AND amount >= ?");
            values.add(filter.min());
        }
        if (filter.with() != null) {
            where.append(" AND counterparty = ?");
            values.add(filter.with().toString());
        }
        if (filter.profiles() != null) {
            where.append(filter.profiles().isEmpty() ? " AND profile IS NULL" : " AND ("
                    + String.join(" OR ", Collections.nCopies(filter.profiles().size(), "profile LIKE ?")) + ")");
            filter.profiles().forEach(start -> values.add(start + "%"));
        }
        values.add(Math.max(1, limit));
        values.add(Math.max(0, filter.offset()));
        String sql = """
                SELECT uuid, username, source, action, amount, incoming, counterparty, counterparty_name,
                       item, balance_after, note, created_at, kind, profile, counterparty_profile
                FROM econguard_ledger WHERE uuid = ?%s ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
                """.formatted(where);
        List<Row> events = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.size(); i++) {
                statement.setObject(i + 1, values.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    events.add(new Row(readEvent(rs), rs.getLong("created_at"), rs.getString("kind")));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not read ledger for " + uuid + ": " + exception.getMessage());
        }
        return events;
    }

    private MoneyEvent readEvent(ResultSet rs) throws SQLException {
        double balanceAfter = rs.getDouble("balance_after");
        if (rs.wasNull()) {
            balanceAfter = Double.NaN;
        }
        String counterparty = rs.getString("counterparty");
        return MoneyEvent.builder(UUID.fromString(rs.getString("uuid")), rs.getString("username"))
                .source(rs.getString("source"))
                .action(rs.getString("action"))
                .amount(rs.getDouble("amount"))
                .incoming(rs.getInt("incoming") != 0)
                .counterparty(counterparty == null ? null : UUID.fromString(counterparty), rs.getString("counterparty_name"))
                .item(rs.getString("item"))
                .balanceAfter(balanceAfter)
                .note(rs.getString("note"))
                .profiles(rs.getString("profile"), rs.getString("counterparty_profile"))
                .build();
    }

    /** The most recent ledger rows between two specific players, in either direction, newest first. */
    public List<MoneyEvent> pairRecent(UUID a, UUID b, int limit) {
        return pairRows(a, b, limit, true).stream().map(Row::event).toList();
    }

    /** {@link #pairRecent} with the time of each row. */
    public List<Row> pairRecentRows(UUID a, UUID b, int limit) {
        return pairRows(a, b, limit, false);
    }

    private List<Row> pairRows(UUID a, UUID b, int limit, boolean moneyOnly) {
        flushBeforeRead();
        String sql = """
                SELECT uuid, username, source, action, amount, incoming, counterparty, counterparty_name,
                       item, balance_after, note, created_at, kind, profile, counterparty_profile
                FROM econguard_ledger
                WHERE ((uuid = ? AND counterparty = ?) OR (uuid = ? AND counterparty = ?))%s
                ORDER BY created_at DESC, id DESC LIMIT ?
                """.formatted(moneyOnly ? " AND kind = 'money'" : "");
        List<Row> events = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, a.toString());
            statement.setString(2, b.toString());
            statement.setString(3, b.toString());
            statement.setString(4, a.toString());
            statement.setInt(5, Math.max(1, limit));
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    events.add(new Row(readEvent(rs), rs.getLong("created_at"), rs.getString("kind")));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not read the pair ledger: " + exception.getMessage());
        }
        return events;
    }

    /**
     * Totals received by each side of a pair from the other, as {@code player -> {count, sum}} over
     * the incoming rows. Two entries at most; a player who never received anything is simply absent.
     */
    public java.util.Map<UUID, double[]> pairTotals(UUID a, UUID b) {
        flushBeforeRead();
        String sql = """
                SELECT uuid, COUNT(*) c, SUM(amount) s
                FROM econguard_ledger
                WHERE incoming = 1 AND kind = 'money'
                  AND ((uuid = ? AND counterparty = ?) OR (uuid = ? AND counterparty = ?))
                GROUP BY uuid
                """;
        java.util.Map<UUID, double[]> out = new java.util.HashMap<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, a.toString());
            statement.setString(2, b.toString());
            statement.setString(3, b.toString());
            statement.setString(4, a.toString());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    out.put(UUID.fromString(rs.getString("uuid")),
                            new double[]{rs.getLong("c"), rs.getDouble("s")});
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not total the pair ledger: " + exception.getMessage());
        }
        return out;
    }

    /**
     * Total received by {@code receiver} since {@code sinceEpochSecond}, from everyone or only from
     * {@code payer}. Reads the shared ledger, so it counts payments recorded on every server. Blocks on
     * the database: call it off the main thread.
     */
    public double receivedSince(UUID receiver, UUID payer, long sinceEpochSecond) {
        if (dataSource == null) {
            return 0.0;                          // closed while a check was in flight
        }
        flushBeforeRead();
        // summed here rather than in SQL: a sale's row holds the full price and its note the part that counts
        String sql = "SELECT amount, note FROM econguard_ledger WHERE uuid = ? AND incoming = 1 AND created_at >= ?"
                // a refund is the player's own money coming back, see AbuseMonitor.isRefund
                + (payer == null ? " AND NOT (counterparty IS NULL AND LOWER(action) LIKE '%refund')"
                        : " AND counterparty = ?");
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, receiver.toString());
            statement.setLong(2, sinceEpochSecond);
            if (payer != null) {
                statement.setString(3, payer.toString());
            }
            try (ResultSet rs = statement.executeQuery()) {
                double total = 0.0;
                while (rs.next()) {
                    total += CountedNote.counted(rs.getDouble(1), rs.getString(2));
                }
                return total;
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not total recent payments to " + receiver + ": " + exception.getMessage());
            return 0.0;
        }
    }

    /**
     * How much {@code receiver} took out of a coop bank since an epoch second that {@code depositor} had put in, or
     * any other member when null, see {@link CoopBank}. Blocks.
     */
    public double coopShares(UUID receiver, UUID depositor, long since) {
        flushBeforeRead();
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement("SELECT SUM(amount) FROM econguard_ledger"
                     + " WHERE uuid = ? AND created_at >= ? AND incoming = 1 AND source = ? AND action = ?"
                     + (depositor == null ? "" : " AND counterparty = ?"))) {
            select.setString(1, receiver.toString());
            select.setLong(2, since);
            select.setString(3, CoopBank.SOURCE);
            select.setString(4, CoopBank.ACTION);
            if (depositor != null) {
                select.setString(5, depositor.toString());
            }
            try (ResultSet rs = select.executeQuery()) {
                return rs.next() ? rs.getDouble(1) : 0;
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not total the coop bank money of " + receiver + ": "
                    + exception.getMessage());
            return 0;
        }
    }

    /**
     * What each other player gave {@code receiver} since an epoch second, counted as {@link #receivedSince}
     * counts it, largest first. Blocks.
     */
    public List<Payer> givers(UUID receiver, long since) {
        flushBeforeRead();
        java.util.Map<UUID, Payer> givers = new java.util.HashMap<>();
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement(
                     "SELECT counterparty, counterparty_name, amount, note FROM econguard_ledger WHERE uuid = ?"
                             + " AND created_at >= ? AND incoming = 1 AND counterparty IS NOT NULL")) {
            select.setString(1, receiver.toString());
            select.setLong(2, since);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    double counted = CountedNote.counted(rs.getDouble(3), rs.getString(4));
                    if (counted > 0) {
                        UUID giver = UUID.fromString(rs.getString(1));
                        givers.merge(giver, new Payer(giver, rs.getString(2), 1, counted), (a, b) -> new Payer(giver,
                                b.name() == null ? a.name() : b.name(), a.count() + 1, a.amount() + b.amount()));
                    }
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not read who paid " + receiver + ": " + exception.getMessage());
            return List.of();
        }
        return givers.values().stream()
                .sorted(java.util.Comparator.comparingDouble(Payer::amount).reversed()).toList();
    }

    /**
     * Whether this server is the one to announce {@code key}: true once per time {@code since} moves past the
     * last announcement, over all servers sharing the database. True when the database cannot tell. Blocks.
     */
    public boolean claimAlert(String key, long now, long since) {
        try {
            return tx().inTransaction(tx -> {
                try (PreparedStatement update = tx.connection().prepareStatement(
                        "UPDATE econguard_alerts SET announced_at = ? WHERE id = ? AND announced_at < ?")) {
                    update.setLong(1, now);
                    update.setString(2, key);
                    update.setLong(3, since);
                    if (update.executeUpdate() > 0) {
                        return true;
                    }
                }
                try (PreparedStatement insert = tx.connection().prepareStatement(tx.dialect().insertIgnore()
                        + " INTO econguard_alerts (id, announced_at) VALUES (?, ?)")) {
                    insert.setString(1, key);
                    insert.setLong(2, now);
                    return insert.executeUpdate() > 0;
                }
            });
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not note an alert as sent: " + exception.getMessage());
            return true;
        }
    }

    /** What two players received from each other since an epoch second, money and items, newest first. Blocks. */
    public List<Row> exchanged(UUID a, UUID b, long since) {
        flushBeforeRead();
        List<Row> rows = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement("""
                SELECT uuid, username, source, action, amount, incoming, counterparty, counterparty_name,
                       item, balance_after, note, created_at, kind, profile, counterparty_profile
                FROM econguard_ledger
                WHERE ((uuid = ? AND counterparty = ?) OR (uuid = ? AND counterparty = ?))
                  AND incoming = 1 AND created_at >= ?
                ORDER BY created_at DESC, id DESC LIMIT 1000""")) {
            select.setString(1, a.toString());
            select.setString(2, b.toString());
            select.setString(3, b.toString());
            select.setString(4, a.toString());
            select.setLong(5, since);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Row(readEvent(rs), rs.getLong("created_at"), rs.getString("kind")));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not read what " + a + " and " + b + " exchanged: "
                    + exception.getMessage());
            return List.of();
        }
        return rows;
    }

    public long countLedger() {
        flushBeforeRead();
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM econguard_ledger")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException exception) {
            return -1L;
        }
    }

    private void loadFlagCache() {
        try {
            flaggedCache = readFlags();
            readClears().forEach(this::noteCleared);
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not preload the flag cache: " + exception.getMessage());
        }
    }

    // how far back clears are read: longer than any detection window anyone sets
    private static final long CLEARS_LOOKBACK_SECONDS = 7L * 24 * 3600;
    private final java.util.Map<UUID, Long> clearedAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The epoch second this player's flags were last cleared, on any server sharing the database (as of
     * the last refresh), or 0. Money received up to that second has been looked at by staff: the
     * detection windows count only what arrived after it. O(1), any thread.
     */
    public long clearedAt(UUID uuid) {
        return uuid == null ? 0L : clearedAt.getOrDefault(uuid, 0L);
    }

    private void noteCleared(UUID uuid, long time) {
        clearedAt.merge(uuid, time, Math::max);
    }

    private java.util.Map<UUID, Long> readClears() throws SQLException {
        java.util.Map<UUID, Long> clears = new java.util.HashMap<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT uuid, MAX(cleared_at) FROM econguard_flag_history WHERE cleared_at >= ? GROUP BY uuid")) {
            statement.setLong(1, Instant.now().getEpochSecond() - CLEARS_LOOKBACK_SECONDS);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    try {
                        clears.put(UUID.fromString(rs.getString(1)), rs.getLong(2));
                    } catch (IllegalArgumentException ignored) {
                        // a malformed row clears nobody
                    }
                }
            }
        }
        return clears;
    }

    private void pruneClears() {
        long since = Instant.now().getEpochSecond() - CLEARS_LOOKBACK_SECONDS;
        clearedAt.values().removeIf(time -> time < since);
    }

    /** Reports another running server with this server's id, as a copied server folder has. Not the main thread. */
    public void checkServerId() {
        if (duplicates == null || dataSource == null) {
            return;
        }
        try {
            duplicates.beat();
        } catch (SQLException exception) {
            if (dataSource == null) {
                return;     // closed meanwhile, the server is stopping
            }
            plugin.getLogger().warning("Could not check for a second server with this server's id: "
                    + exception.getMessage());
        }
    }

    /**
     * Re-reads the flags table, so flags raised or cleared on other servers sharing the database reach
     * this server's trade checks. Any thread. Skipped when this server changed a flag while it read: the
     * next refresh picks that up instead of undoing it.
     */
    public void refreshFlags() {
        if (dataSource == null) {
            return;
        }
        long before = flagChanges.get();
        try {
            // flags first, then clears: a clear that lands between the two reads is then in the clears
            java.util.Map<UUID, java.util.Map<String, FlagState>> fresh = readFlags();
            java.util.Map<UUID, Long> clears = readClears();
            synchronized (flagChanges) {
                // clear times before the flags, so no payment sees a player unflagged with the old money
                clears.forEach(this::noteCleared);
                if (flagChanges.get() == before) {
                    flaggedCache = fresh;
                }
            }
            pruneClears();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not refresh flags from the database: " + exception.getMessage());
        }
    }

    private java.util.Map<UUID, java.util.Map<String, FlagState>> readFlags() throws SQLException {
        java.util.Map<UUID, java.util.Map<String, FlagState>> flags = new java.util.concurrent.ConcurrentHashMap<>();
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT uuid, type, state FROM econguard_flags")) {
            while (rs.next()) {
                try {
                    flags.computeIfAbsent(UUID.fromString(rs.getString(1)),
                            id -> new java.util.concurrent.ConcurrentHashMap<>()).put(rs.getString(2), state(rs));
                } catch (IllegalArgumentException ignored) {
                    // a malformed row can't veto anyone; getFlags() will surface it
                }
            }
        }
        return flags;
    }

    // every local change to the mirror goes through here, so a refresh racing it is dropped
    private void changeFlags(java.util.function.Consumer<java.util.Map<UUID, java.util.Map<String, FlagState>>> change) {
        synchronized (flagChanges) {
            flagChanges.incrementAndGet();
            change.accept(flaggedCache);
        }
    }

    /** Whether this player is flagged, from the in-memory mirror. O(1), any thread. */
    public boolean isFlaggedFast(UUID uuid) {
        return flaggedCache.containsKey(uuid);
    }

    /** Whether this player holds a flag of this type, from the in-memory mirror. O(1), any thread. */
    public boolean isFlaggedFast(UUID uuid, String type) {
        java.util.Map<String, FlagState> types = flaggedCache.get(uuid);
        return types != null && types.containsKey(type);
    }

    private void cacheFlag(UUID uuid, String type) {
        changeFlags(cache -> cache.computeIfAbsent(uuid, id -> new java.util.concurrent.ConcurrentHashMap<>())
                .putIfAbsent(type, FlagState.OPEN));
    }

    /** How many players are currently flagged, from the in-memory mirror. */
    public int flaggedCount() {
        return flaggedCache.size();
    }

    /** {@link #flaggedCount} without the players whose every flag has been confirmed as abuse. */
    public int awaitingReview() {
        int count = 0;
        for (java.util.Map<String, FlagState> flags : flaggedCache.values()) {
            if (flags.values().stream().anyMatch(state -> state != FlagState.ABUSE)) {
                count++;
            }
        }
        return count;
    }

    /**
     * How {@link #saveFlag} ended. EXISTING: the player already held this flag, e.g. raised on another
     * server. CLEARED: staff cleared the player after the flag was raised, so it was not saved.
     */
    public enum FlagSave { CREATED, EXISTING, CLEARED, FAILED }

    /**
     * Saves a flag, or refreshes its reason and time if the player already holds that type. Only a
     * CREATED flag should be announced: with servers sharing the database, the first one to save it does.
     */
    public FlagSave saveFlag(Flag flag) {
        return saveFlag(flag, Long.MAX_VALUE);
    }

    /**
     * {@link #saveFlag(Flag)}, unless the player was cleared since the flag was raised.
     *
     * @param clearedBefore {@link #clearedAt} at the moment the flag was raised
     */
    public FlagSave saveFlag(Flag flag, long clearedBefore) {
        String update = "UPDATE econguard_flags SET username = ?, reason = ?, created_at = ? WHERE uuid = ? AND type = ?";
        try {
            FlagSave saved = db.inTransaction(tx -> {
                Connection connection = tx.connection();
                try (PreparedStatement insert = connection.prepareStatement(tx.dialect().insertIgnore()
                        + " INTO econguard_flags (uuid, username, type, reason, created_at) VALUES (?, ?, ?, ?, ?)")) {
                    insert.setString(1, flag.player().toString());
                    insert.setString(2, flag.playerName());
                    insert.setString(3, flag.type());
                    insert.setString(4, flag.reason());
                    insert.setLong(5, flag.timestamp());
                    if (insert.executeUpdate() > 0) {
                        // looked up after the insert, which waits for a clear another server has under way
                        long cleared = lastClear(connection, flag.player(), tx.dialect().forUpdate());
                        if (cleared <= clearedBefore || cleared < flag.timestamp()) {
                            return FlagSave.CREATED;
                        }
                        try (PreparedStatement undo = connection.prepareStatement(
                                "DELETE FROM econguard_flags WHERE uuid = ? AND type = ?")) {
                            undo.setString(1, flag.player().toString());
                            undo.setString(2, flag.type());
                            undo.executeUpdate();
                        }
                        return FlagSave.CLEARED;
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(update)) {
                    statement.setString(1, flag.playerName());
                    statement.setString(2, flag.reason());
                    statement.setLong(3, flag.timestamp());
                    statement.setString(4, flag.player().toString());
                    statement.setString(5, flag.type());
                    statement.executeUpdate();
                }
                return FlagSave.EXISTING;
            });
            if (saved != FlagSave.CLEARED) {
                cacheFlag(flag.player(), flag.type());
            }
            return saved;
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not save flag for " + flag.player() + ": " + exception.getMessage());
            return FlagSave.FAILED;
        }
    }

    // lock: a locking read also sees what was committed after this transaction started
    private static long lastClear(Connection connection, UUID uuid, String lock) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT cleared_at FROM econguard_flag_history WHERE uuid = ? ORDER BY cleared_at DESC LIMIT 1" + lock)) {
            select.setString(1, uuid.toString());
            try (ResultSet rs = select.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    public List<Flag> getFlags() {
        return notedFlags().stream().map(NotedFlag::flag).toList();
    }

    private static final String FLAG_SELECT = "SELECT uuid, username, type, reason, created_at, note,"
            + " noted_by, state, state_by, state_at FROM econguard_flags";

    private static NotedFlag readFlag(ResultSet rs) throws SQLException {
        return new NotedFlag(new Flag(UUID.fromString(rs.getString("uuid")), rs.getString("username"),
                rs.getString("type"), rs.getString("reason"), rs.getLong("created_at")),
                rs.getString("note"), rs.getString("noted_by"), state(rs), rs.getString("state_by"), rs.getLong("state_at"));
    }

    // null on a flag nobody has marked
    private static FlagState state(ResultSet rs) throws SQLException {
        FlagState state = FlagState.of(rs.getString("state"));
        return state == null ? FlagState.OPEN : state;
    }

    /** The open flags with their notes, newest first. Blocks on the database. */
    public List<NotedFlag> notedFlags() {
        List<NotedFlag> flags = new ArrayList<>();
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(FLAG_SELECT + " ORDER BY created_at DESC")) {
            while (rs.next()) {
                flags.add(readFlag(rs));
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not load flags: " + exception.getMessage());
        }
        return flags;
    }

    public boolean clearFlag(UUID uuid) {
        return !clear(uuid, null, null).isEmpty();
    }

    public boolean clearFlag(UUID uuid, String clearedBy) {
        return !clear(uuid, clearedBy, null).isEmpty();
    }

    /**
     * A flag with what staff wrote about it.
     *
     * @param stateBy who marked it last, or null
     * @param stateAt epoch second of that, or 0
     */
    public record NotedFlag(Flag flag, String note, String notedBy, FlagState state, String stateBy, long stateAt) {
    }

    /** What staff decided about a cleared flag: {@link #LEGIT} or {@link #ABUSE}. */
    public static final String LEGIT = "legit";
    public static final String ABUSE = FlagState.ABUSE.id();

    /**
     * A flag that was cleared. {@code clearedBy} and {@code note} may be null.
     *
     * @param outcome   {@link #LEGIT}, {@link #ABUSE} or null when nobody said
     * @param outcomeBy who decided that, or null
     */
    public record ClearedFlag(Flag flag, long clearedAt, String clearedBy, String note, String outcome,
                              String outcomeBy) {
    }

    private static ClearedFlag cleared(NotedFlag flag, long now, String by, String note, String outcome) {
        String staff = fit(by, 64);
        boolean confirmed = outcome == null && flag.state() == FlagState.ABUSE;
        return new ClearedFlag(flag.flag(), now, staff, fit(joined(flag.note(), note), 512),
                confirmed ? ABUSE : outcome, confirmed ? flag.stateBy() : outcome == null ? null : staff);
    }

    /**
     * Clears every flag of a player and records each in {@code flag_history} with {@code clearedBy}
     * (a staff name, "console", or null when an API caller did not say) and the note. A note already on the
     * flag is kept in front of it. Blocks on the database.
     *
     * @return the flags that were cleared, empty when there were none or the database failed
     */
    public List<ClearedFlag> clear(UUID uuid, String clearedBy, String note) {
        return clear(uuid, clearedBy, note, null);
    }

    /** {@link #clear(UUID, String, String)} with an outcome; null keeps the one a flag was marked with. */
    public List<ClearedFlag> clear(UUID uuid, String clearedBy, String note, String outcome) {
        long now = Instant.now().getEpochSecond();
        try {
            long[] elsewhere = new long[1];
            List<ClearedFlag> cleared = db.inTransaction(tx -> {
                Connection connection = tx.connection();
                // lock the rows first, so two servers clearing the same player wait for each other
                // instead of deadlocking between the copy and the delete
                List<ClearedFlag> held = new ArrayList<>();
                try (PreparedStatement lock = connection.prepareStatement(
                        FLAG_SELECT + " WHERE uuid = ?" + tx.dialect().forUpdate())) {
                    lock.setString(1, uuid.toString());
                    try (ResultSet rs = lock.executeQuery()) {
                        while (rs.next()) {
                            held.add(cleared(readFlag(rs), now, clearedBy, note, outcome));
                        }
                    }
                }
                if (held.isEmpty()) {
                    // another server may have cleared it a moment ago: its clear starts the windows over here too
                    elsewhere[0] = lastClear(connection, uuid, "");
                    return held;
                }
                saveCleared(connection, held);
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM econguard_flags WHERE uuid = ?")) {
                    delete.setString(1, uuid.toString());
                    delete.executeUpdate();
                }
                return held;
            });
            // the clear time goes in before the flag leaves the mirror, so a payment checked in between
            // never sees the player unflagged with the old money still counting
            if (!cleared.isEmpty()) {
                noteCleared(uuid, now);
            } else if (elsewhere[0] > 0) {
                noteCleared(uuid, elsewhere[0]);
            }
            // removed even when nothing was deleted here: another server may have cleared it first
            changeFlags(cache -> cache.remove(uuid));
            return cleared;
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not clear flag for " + uuid + ": " + exception.getMessage());
            return List.of();
        }
    }

    public void clearFlags() {
        clearAll(null, null);
    }

    public void clearFlags(String clearedBy) {
        clearAll(clearedBy, null);
    }

    /** {@link #clear} for every flagged player. Null when the database failed. */
    public List<ClearedFlag> clearAll(String clearedBy, String note) {
        long now = Instant.now().getEpochSecond();
        try {
            List<ClearedFlag> cleared = db.inTransaction(tx -> {
                Connection connection = tx.connection();
                List<ClearedFlag> held = new ArrayList<>();
                // the locked read decides who is cleared, so a flag raised meanwhile is either in it or kept
                try (Statement lock = connection.createStatement();
                     ResultSet rs = lock.executeQuery(FLAG_SELECT + tx.dialect().forUpdate())) {
                    while (rs.next()) {
                        try {
                            held.add(cleared(readFlag(rs), now, clearedBy, note, null));
                        } catch (IllegalArgumentException ignored) {
                            // a malformed row is deleted with the rest
                        }
                    }
                }
                saveCleared(connection, held);
                try (Statement delete = connection.createStatement()) {
                    delete.executeUpdate("DELETE FROM econguard_flags");
                }
                return held;
            });
            cleared.forEach(flag -> noteCleared(flag.flag().player(), now));
            changeFlags(java.util.Map::clear);
            try {
                readClears().forEach(this::noteCleared); // flags another server cleared since the last refresh
            } catch (SQLException exception) {
                plugin.getLogger().warning("Could not read the latest flag clears: " + exception.getMessage());
            }
            return cleared;
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not clear flags: " + exception.getMessage());
            return null;
        }
    }

    private static void saveCleared(Connection connection, List<ClearedFlag> flags) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO econguard_flag_history (uuid, username, type, reason, raised_at, cleared_at, cleared_by, note,
                                                    outcome, outcome_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")) {
            for (ClearedFlag cleared : flags) {
                insert.setString(1, cleared.flag().player().toString());
                insert.setString(2, cleared.flag().playerName());
                insert.setString(3, cleared.flag().type());
                insert.setString(4, cleared.flag().reason());
                insert.setLong(5, cleared.flag().timestamp());
                insert.setLong(6, cleared.clearedAt());
                insert.setString(7, cleared.clearedBy());
                insert.setString(8, cleared.note());
                insert.setString(9, cleared.outcome());
                insert.setString(10, cleared.outcomeBy());
                insert.addBatch();
            }
            if (!flags.isEmpty()) {
                insert.executeBatch();
            }
        }
    }

    private static String joined(String first, String second) {
        if (second == null || second.isBlank()) {
            return first;
        }
        return first == null || first.isBlank() ? second : first + "; " + second;
    }

    /** Puts a note on every open flag of a player, replacing the last one. False when there is no flag. Blocks. */
    public boolean noteFlag(UUID uuid, String staff, String note) {
        try (Connection connection = connection();
             PreparedStatement update = connection.prepareStatement(
                     "UPDATE econguard_flags SET note = ?, noted_by = ? WHERE uuid = ?")) {
            update.setString(1, fit(note, 512));
            update.setString(2, fit(staff, 64));
            update.setString(3, uuid.toString());
            return update.executeUpdate() > 0;
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not save a note for " + uuid + ": " + exception.getMessage());
            return false;
        }
    }

    /**
     * Marks every flag of a player, with a note when one is given. Blocks on the database.
     *
     * @return the flags as they were before, empty when the player has none, null when the database failed
     */
    public List<NotedFlag> markFlags(UUID uuid, FlagState state, String staff, String note) {
        try {
            List<NotedFlag> before = db.inTransaction(tx -> {
                Connection connection = tx.connection();
                List<NotedFlag> held = new ArrayList<>();
                try (PreparedStatement lock = connection.prepareStatement(
                        FLAG_SELECT + " WHERE uuid = ?" + tx.dialect().forUpdate())) {
                    lock.setString(1, uuid.toString());
                    try (ResultSet rs = lock.executeQuery()) {
                        while (rs.next()) {
                            held.add(readFlag(rs));
                        }
                    }
                }
                try (PreparedStatement update = connection.prepareStatement("UPDATE econguard_flags"
                        + " SET state = ?, state_by = ?, state_at = ?, note = COALESCE(?, note),"
                        + " noted_by = CASE WHEN ? IS NULL THEN noted_by ELSE ? END WHERE uuid = ?")) {
                    update.setString(1, state.id());
                    update.setString(2, fit(staff, 64));
                    update.setLong(3, Instant.now().getEpochSecond());
                    update.setString(4, fit(note, 512));
                    update.setString(5, fit(note, 512));
                    update.setString(6, fit(staff, 64));
                    update.setString(7, uuid.toString());
                    update.executeUpdate();
                }
                return held;
            });
            changeFlags(cache -> cache.computeIfPresent(uuid, (id, flags) -> {
                before.forEach(flag -> flags.computeIfPresent(flag.flag().type(), (type, old) -> state));
                return flags;
            }));
            return before;
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not mark the flags of " + uuid + ": " + exception.getMessage());
            return null;
        }
    }

    /** How many cleared flags ended with each outcome; the key is "" where nobody said. Blocks. */
    public java.util.Map<String, Long> outcomes() {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT COALESCE(outcome, ''), COUNT(*) FROM econguard_flag_history GROUP BY COALESCE(outcome, '')")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getLong(2));
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not count the cleared flags: " + exception.getMessage());
        }
        return out;
    }

    /** Cleared flags of a player, or of everyone when {@code uuid} is null, newest first. Blocks. */
    public List<ClearedFlag> clearedFlags(UUID uuid, int limit) {
        List<ClearedFlag> out = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement("""
                SELECT uuid, username, type, reason, raised_at, cleared_at, cleared_by, note, outcome, outcome_by
                FROM econguard_flag_history%s
                ORDER BY cleared_at DESC, id DESC LIMIT ?""".formatted(uuid == null ? "" : " WHERE uuid = ?"))) {
            int index = 1;
            if (uuid != null) {
                select.setString(index++, uuid.toString());
            }
            select.setInt(index, Math.max(1, limit));
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    out.add(new ClearedFlag(new Flag(UUID.fromString(rs.getString(1)), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getLong(5)), rs.getLong(6), rs.getString(7),
                            rs.getString(8), rs.getString(9), rs.getString(10)));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not load cleared flags: " + exception.getMessage());
        }
        return out;
    }

    /** Money movements per day, source and action, both days included. Null when it cannot be read. Blocks. */
    public List<EconomyTotals.Day> economy(java.time.LocalDate from, java.time.LocalDate to) {
        flushBeforeRead();
        try (Connection connection = connection()) {
            return EconomyTotals.read(connection, from, to);
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not read the economy totals: " + exception.getMessage());
            return null;
        }
    }

    /** Whether a server has already sent this day's digest; also true when that cannot be read. Blocks. */
    public boolean digestSent(java.time.LocalDate day) {
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement("SELECT 1 FROM econguard_digest WHERE day = ?")) {
            select.setString(1, day.toString());
            try (ResultSet rs = select.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException exception) {
            return true;
        }
    }

    /** True for the one server that gets to send this day's digest. Blocks. */
    public boolean claimDigest(java.time.LocalDate day) {
        try {
            return db.inTransaction(tx -> {
                try (PreparedStatement insert = tx.connection().prepareStatement(
                        tx.dialect().insertIgnore() + " INTO econguard_digest (day) VALUES (?)")) {
                    insert.setString(1, day.toString());
                    return insert.executeUpdate() > 0;
                }
            });
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not send the economy digest: " + exception.getMessage());
            return false;
        }
    }

    /** What one player was paid by another. */
    public record Payer(UUID uuid, String name, long count, double amount) {
    }

    /** Who paid a player the most money since an epoch second, largest first. Blocks. */
    public List<Payer> payers(UUID receiver, long since, int limit) {
        flushBeforeRead();
        List<Payer> out = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement select = connection.prepareStatement("""
                SELECT counterparty, MAX(counterparty_name), COUNT(*), SUM(amount) FROM econguard_ledger
                WHERE uuid = ? AND created_at >= ? AND incoming = 1 AND kind = 'money' AND counterparty IS NOT NULL
                GROUP BY counterparty ORDER BY SUM(amount) DESC LIMIT ?""")) {
            select.setString(1, receiver.toString());
            select.setLong(2, since);
            select.setInt(3, Math.max(1, limit));
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    out.add(new Payer(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getDouble(4)));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not read who paid " + receiver + ": " + exception.getMessage());
        }
        return out;
    }

    /**
     * Prunes old ledger rows beyond the per-player cap. The first pass covers every player; later passes
     * only players with rows since the previous pass, since nobody else can have gone over the cap.
     */
    public int prune(int maxPerPlayer) {
        return prune(maxPerPlayer, 0);
    }

    /** {@link #prune(int)}, and with {@code retentionDays} above 0 also every row older than that. */
    public int prune(int maxPerPlayer, int retentionDays) {
        return prune(maxPerPlayer, retentionDays, List.of());
    }

    /**
     * {@link #prune(int, int)} with some sources counted apart: a player keeps {@code maxPerPlayer} rows of
     * each of them, and as many of all the others together.
     */
    public int prune(int maxPerPlayer, int retentionDays, java.util.Collection<String> separateSources) {
        if (dataSource == null) {
            return 0;
        }
        // servers sharing the database take turns: the holder keeps the daily job until it stops
        try {
            if (mysql() && !lease.tryAcquireOrRenew(PRUNE_JOB, PRUNE_LEASE)) {
                return 0;
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not check whether another server is pruning the ledger: "
                    + exception.getMessage());
            return 0;
        }
        flushBeforeRead();
        int expired = 0;
        try {
            try (Connection connection = connection()) {
                EconomyTotals.prune(connection, java.time.LocalDate.now());
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DELETE FROM econguard_alerts WHERE announced_at < "
                            + (Instant.now().getEpochSecond() - 90 * 86_400L));
                }
            }
            if (retentionDays > 0) {
                expired = pruneOlder(Instant.now().getEpochSecond() - retentionDays * 86_400L);
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not prune old ledger rows: " + exception.getMessage());
        }
        return maxPerPlayer <= 0 ? expired : expired + prunePerPlayer(maxPerPlayer, separateSources);
    }

    // a flagged player's rows stay, whatever their age, until the flag is cleared
    private int pruneOlder(long before) throws SQLException {
        int removed = 0;
        while (true) {
            List<Long> doomed = new ArrayList<>();
            try (Connection connection = connection();
                 PreparedStatement select = connection.prepareStatement("SELECT id FROM econguard_ledger WHERE created_at < ?"
                         + " AND uuid NOT IN (SELECT uuid FROM econguard_flags) LIMIT " + PRUNE_CHUNK)) {
                select.setLong(1, before);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        doomed.add(rs.getLong(1));
                    }
                }
            }
            if (!doomed.isEmpty()) {
                removed += delete(doomed);
            }
            if (doomed.size() < PRUNE_CHUNK) {
                return removed;
            }
        }
    }

    private int prunePerPlayer(int maxPerPlayer, java.util.Collection<String> separateSources) {
        java.util.Set<String> separate = new java.util.TreeSet<>();
        for (String source : separateSources) {
            if (source != null && !source.isBlank()) {
                separate.add(source.trim().toLowerCase(Locale.ROOT));
            }
        }
        // rows carry the time they were recorded, which a retried flush can insert a little later
        long passStart = Instant.now().getEpochSecond() - PRUNE_OVERLAP_SECONDS;
        String select = prunedSince == 0
                ? "SELECT uuid FROM econguard_ledger GROUP BY uuid HAVING COUNT(*) > ?"
                : "SELECT DISTINCT uuid FROM econguard_ledger WHERE created_at >= ?";
        List<String> players = new ArrayList<>();
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(select)) {
            if (prunedSince == 0) {
                statement.setInt(1, maxPerPlayer);
            } else {
                statement.setLong(1, prunedSince);
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    players.add(rs.getString(1));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not prune ledger: " + exception.getMessage());
            return 0;
        }
        int removed = 0;
        try {
            // players skipped while flagged are checked again on every pass, since a later pass only
            // looks at players with new rows
            java.util.Set<String> toCheck = new java.util.LinkedHashSet<>(players);
            toCheck.addAll(skippedFlagged);
            for (String player : toCheck) {
                // a flagged player's history is the evidence staff review; it stays until the flag is cleared
                if (isFlaggedFast(UUID.fromString(player))) {
                    skippedFlagged.add(player);
                    continue;
                }
                skippedFlagged.remove(player);
                removed += prunePlayer(player, maxPerPlayer, separate, true);
                for (String source : separate) {
                    removed += prunePlayer(player, maxPerPlayer, List.of(source), false);
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not prune ledger: " + exception.getMessage());
            return removed;
        }
        prunedSince = passStart;
        return removed;
    }

    // Deletes a chunk at a time, so other servers' inserts only ever wait for one small delete.
    // sources: the rows to look at, or with except the ones to leave out
    private int prunePlayer(String player, int keep, java.util.Collection<String> sources, boolean except)
            throws SQLException {
        String of = sources.isEmpty() ? "" : " AND LOWER(source) " + (except ? "NOT IN (" : "IN (")
                + String.join(",", java.util.Collections.nCopies(sources.size(), "?")) + ")";
        long oldestKept;
        long oldestKeptId;
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT created_at, id FROM econguard_ledger WHERE uuid = ?" + of + " ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET ?")) {
            statement.setString(1, player);
            int next = setAll(statement, 2, sources);
            statement.setInt(next, keep - 1);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                oldestKept = rs.getLong(1);
                oldestKeptId = rs.getLong(2);
            }
        }
        String select = "SELECT id FROM econguard_ledger WHERE uuid = ?" + of + " AND (created_at < ? OR (created_at = ? AND id < ?)) LIMIT "
                + PRUNE_CHUNK;
        int removed = 0;
        while (true) {
            List<Long> doomed = new ArrayList<>();
            try (Connection connection = connection();
                 PreparedStatement statement = connection.prepareStatement(select)) {
                statement.setString(1, player);
                int next = setAll(statement, 2, sources);
                statement.setLong(next, oldestKept);
                statement.setLong(next + 1, oldestKept);
                statement.setLong(next + 2, oldestKeptId);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        doomed.add(rs.getLong(1));
                    }
                }
            }
            if (doomed.isEmpty()) {
                return removed;
            }
            removed += delete(doomed);
            if (doomed.size() < PRUNE_CHUNK) {
                return removed;
            }
        }
    }

    private static int setAll(PreparedStatement statement, int index, java.util.Collection<String> values)
            throws SQLException {
        for (String value : values) {
            statement.setString(index++, value);
        }
        return index;
    }

    private int delete(List<Long> ids) throws SQLException {
        String delete = "DELETE FROM econguard_ledger WHERE id IN ("
                + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(delete)) {
            for (int i = 0; i < ids.size(); i++) {
                statement.setLong(i + 1, ids.get(i));
            }
            return statement.executeUpdate();
        }
    }

    // holds the flush lock so it cannot interleave with a background flush()
    public void close() {
        flushLock.lock();
        try {
            closeLocked();
        } finally {
            flushLock.unlock();
        }
    }

    private void closeLocked() {
        // one flush takes at most FLUSH_BATCH_CAP rows; a row the database keeps refusing gives up after
        // FLUSH_ATTEMPTS. Stops when the database cannot be reached, rather than waiting out the connection
        // timeout each pass, and saves what is left to the pending file for the next start.
        // During an outage nothing is tried: each try would hold the server's shutdown for a connection timeout.
        for (int pass = 0; outageSince == 0 && !writeQueue.isEmpty() && pass < 1000; pass++) {
            if (!flushQueued()) {
                break;
            }
        }
        spillQueue();
        if (dataSource == null) {
            return;
        }
        if (!mysql()) {
            try (Connection connection = connection();
                 Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (SQLException ignored) {
            }
        }
        closeDatabase();
    }

    // reads can still arrive from another plugin or an async task while the plugin stops
    TxRunner tx() throws SQLException {
        if (dataSource == null) {
            throw new SQLException("the database is closed");
        }
        return db;
    }

    Connection connection() throws SQLException {
        DataSource source = dataSource;
        if (source == null) {
            throw new SQLException("the ledger is closed");
        }
        return source.getConnection();
    }

    private void closeDatabase() {
        dataSource = null;
        if (database != null) {
            database.close();
            database = null;
        }
    }

    private void spillQueue() {
        if (writeQueue.isEmpty() || pending == null) {
            return;
        }
        List<PendingRows.Entry> rows = new ArrayList<>();
        Queued row;
        while ((row = poll()) != null) {
            rows.add(entry(row));
        }
        try {
            pending.append(rows);
            plugin.getLogger().warning("Saved " + rows.size() + " ledger rows that could not reach the database to "
                    + pending.file() + "; they are written on the next start.");
        } catch (java.io.IOException exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save " + rows.size() + " unwritten ledger rows to "
                    + pending.file() + "; they are lost.", exception);
        }
    }
}
