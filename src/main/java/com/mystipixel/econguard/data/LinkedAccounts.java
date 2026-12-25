package com.mystipixel.econguard.data;

import com.mystipixel.econguard.util.AddressKey;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Accounts that joined from the same address, for {@code linked-accounts} in config.yml (off by default).
 * Only a keyed hash of each address is stored, and it is deleted after {@code days} without a visit. Every
 * method that touches the database blocks.
 */
public final class LinkedAccounts {

    /** Another account seen on one of the player's addresses. */
    public record Linked(UUID uuid, String name, long lastSeen) {
    }

    private static final String KEY_FILE = "address-key.txt";

    private final JavaPlugin plugin;
    private final Ledger ledger;
    private final Clock clock;
    private AddressKey key;
    // the key file could not be used; tried again after a reload
    private volatile boolean unusable;

    public LinkedAccounts(JavaPlugin plugin, Ledger ledger, Clock clock) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.clock = clock;
    }

    public boolean enabled() {
        return plugin.getConfig().getBoolean("linked-accounts.enabled", false);
    }

    /** Reads the key file again the next time it is needed. */
    public synchronized void reload() {
        key = null;
        unusable = false;
    }

    static void createTables(Connection connection, boolean mysql) throws SQLException {
        String charset = mysql ? " DEFAULT CHARSET=utf8mb4" : "";
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS econguard_addresses (
                        uuid VARCHAR(36) NOT NULL,
                        address VARCHAR(64) NOT NULL,
                        username VARCHAR(32),
                        last_seen BIGINT NOT NULL,
                        PRIMARY KEY (address, uuid)%s
                    )""".formatted(mysql ? ", KEY idx_addresses_uuid (uuid), KEY idx_addresses_seen (last_seen)" : "")
                    + charset);
            if (!mysql) {
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_addresses_uuid ON econguard_addresses(uuid)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_addresses_seen ON econguard_addresses(last_seen)");
            }
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS econguard_address_key (
                        id INT NOT NULL PRIMARY KEY,
                        fingerprint VARCHAR(64) NOT NULL
                    )""" + charset);
        }
    }

    /** Notes that a player is on this address now. Does nothing while the option is off. */
    public void seen(UUID player, String name, InetAddress address) {
        AddressKey current = enabled() && !ledger.away() ? key() : null;
        String hash = current == null ? null : current.hash(address);
        if (hash == null) {
            return;
        }
        try {
            boolean stored = ledger.tx().inTransaction(tx -> {
                Connection connection = tx.connection();
                if (!sameKey(connection, current.fingerprint(), tx.dialect().insertIgnore(), tx.dialect().forUpdate())) {
                    return false;
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE econguard_addresses SET username = ?, last_seen = ? WHERE address = ? AND uuid = ?")) {
                    update.setString(1, name);
                    update.setLong(2, now());
                    update.setString(3, hash);
                    update.setString(4, player.toString());
                    if (update.executeUpdate() > 0) {
                        return true;
                    }
                }
                try (PreparedStatement insert = connection.prepareStatement(tx.dialect().insertIgnore()
                        + " INTO econguard_addresses (uuid, address, username, last_seen) VALUES (?, ?, ?, ?)")) {
                    insert.setString(1, player.toString());
                    insert.setString(2, hash);
                    insert.setString(3, name);
                    insert.setLong(4, now());
                    insert.executeUpdate();
                }
                return true;
            });
            if (!stored) {
                giveUp("linked-accounts: " + KEY_FILE + " is not the one the stored records were made with, so this"
                        + " server adds none. Copy the file from the server that made them and run /econguard reload.");
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not store a linked account: " + exception.getMessage());
        }
    }

    // Hashes made with different keys never match. The first key to store something is the one in use until
    // nothing made with it is left.
    private static boolean sameKey(Connection connection, String fingerprint, String insertIgnore, String lock)
            throws SQLException {
        // no lock while the key is the usual one, so players joining together do not wait for each other
        if (fingerprint.equals(storedKey(connection, ""))) {
            return true;
        }
        String stored = storedKey(connection, lock);
        if (stored == null) {
            try (PreparedStatement insert = connection.prepareStatement(
                    insertIgnore + " INTO econguard_address_key (id, fingerprint) VALUES (1, ?)")) {
                insert.setString(1, fingerprint);
                insert.executeUpdate();
            }
            stored = storedKey(connection, lock);
        }
        if (fingerprint.equals(stored)) {
            return true;
        }
        try (Statement statement = connection.createStatement();
             ResultSet any = statement.executeQuery("SELECT 1 FROM econguard_addresses LIMIT 1")) {
            if (any.next()) {
                return false;
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE econguard_address_key SET fingerprint = ? WHERE id = 1")) {
            update.setString(1, fingerprint);
            update.executeUpdate();
        }
        return true;
    }

    private static String storedKey(Connection connection, String lock) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT fingerprint FROM econguard_address_key WHERE id = 1" + lock)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private synchronized AddressKey key() {
        if (key == null && !unusable) {
            try {
                key = AddressKey.fromFile(plugin.getDataFolder().toPath().resolve(KEY_FILE));
            } catch (IOException exception) {
                giveUp("linked-accounts: " + KEY_FILE + " could not be used, so no accounts are linked: "
                        + exception.getMessage());
            }
        }
        return unusable ? null : key;
    }

    private synchronized void giveUp(String reason) {
        if (!unusable) {
            unusable = true;
            plugin.getLogger().warning(reason);
        }
    }

    /**
     * The other accounts seen on the player's addresses in the last {@code days}, latest first. An address
     * with more than {@code max-accounts-per-address} accounts is left out: that is a school or a shared
     * network, not one person. Empty while the option is off.
     */
    public List<Linked> of(UUID player) throws SQLException {
        List<Linked> linked = new ArrayList<>();
        if (!enabled() || ledger.away()) {
            return linked;
        }
        long since = now() - days() * 86_400L;
        try (Connection connection = ledger.connection();
             PreparedStatement select = connection.prepareStatement("""
                     SELECT other.uuid, other.username, other.last_seen
                     FROM econguard_addresses mine
                     JOIN econguard_addresses other ON other.address = mine.address AND other.uuid <> mine.uuid
                     WHERE mine.uuid = ? AND mine.last_seen >= ? AND other.last_seen >= ?
                       AND (SELECT COUNT(*) FROM econguard_addresses everyone
                            WHERE everyone.address = mine.address AND everyone.last_seen >= ?) <= ?
                     ORDER BY other.last_seen DESC""")) {
            select.setString(1, player.toString());
            select.setLong(2, since);
            select.setLong(3, since);
            select.setLong(4, since);
            select.setInt(5, Math.max(2, plugin.getConfig().getInt("linked-accounts.max-accounts-per-address", 10)));
            try (ResultSet rs = select.executeQuery()) {
                java.util.Set<String> listed = new java.util.HashSet<>();
                while (rs.next()) {
                    // on several shared connections: once, as last seen
                    if (listed.add(rs.getString(1))) {
                        linked.add(new Linked(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3)));
                    }
                }
            }
        }
        return linked;
    }

    /** Deletes what is older than {@code days}, also while the option is off. */
    public void prune() {
        try (Connection connection = ledger.connection();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM econguard_addresses WHERE last_seen < ?")) {
            delete.setLong(1, now() - days() * 86_400L);
            delete.executeUpdate();
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not delete old linked accounts: " + exception.getMessage());
        }
    }

    public int days() {
        return Math.max(1, plugin.getConfig().getInt("linked-accounts.days", 30));
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }
}
