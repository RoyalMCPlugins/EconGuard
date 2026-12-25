package com.mystipixel.econguard.data;

import com.mystipixel.econguard.util.AddressKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LinkedAccountsTest {

    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");

    @TempDir
    Path dir;

    private final List<Ledger> opened = new ArrayList<>();
    private final UUID ann = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();
    private final UUID cid = UUID.randomUUID();

    @AfterEach
    void close() {
        opened.forEach(Ledger::close);
    }

    private record Server(JavaPlugin plugin, YamlConfiguration config, Ledger ledger) {
        LinkedAccounts at(Instant time) {
            return new LinkedAccounts(plugin, ledger, Clock.fixed(time, ZoneOffset.UTC));
        }
    }

    private Server server(String name, String database) throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.set("linked-accounts.enabled", true);
        if (database != null) {
            config.set("storage.type", "MYSQL");
            config.set("storage.mysql.host", "127.0.0.1");
            config.set("storage.mysql.port", Integer.parseInt(System.getenv("EG_TEST_MYSQL_PORT")));
            config.set("storage.mysql.database", database);
            config.set("storage.mysql.username", env("EG_TEST_MYSQL_USER", "root"));
            config.set("storage.mysql.password", env("EG_TEST_MYSQL_PASSWORD", ""));
            config.set("storage.server-id", name);
        }
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("LinkedAccountsTest"));
        when(plugin.getDataFolder()).thenReturn(Files.createDirectories(dir.resolve(name)).toFile());
        Ledger ledger = new Ledger(plugin);
        opened.add(ledger);
        assertTrue(ledger.connect());
        return new Server(plugin, config, ledger);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null ? fallback : value;
    }

    private static InetAddress ip(String text) throws Exception {
        return InetAddress.getByName(text);
    }

    private static List<UUID> ids(List<LinkedAccounts.Linked> linked) {
        return linked.stream().map(LinkedAccounts.Linked::uuid).toList();
    }

    @Test
    void accountsOnOneConnectionAreLinkedUntilTheRecordIsOld() throws Exception {
        Server server = server("a", null);
        LinkedAccounts linked = server.at(NOW);
        linked.seen(ann, "ann", ip("203.0.113.7"));
        linked.seen(bob, "bob", ip("203.0.113.7"));
        linked.seen(bob, "Bobby", ip("203.0.113.7"));
        linked.seen(cid, "cid", ip("203.0.113.8"));
        assertEquals(List.of(new LinkedAccounts.Linked(bob, "Bobby", NOW.getEpochSecond())), linked.of(ann));
        assertEquals(List.of(), linked.of(cid));

        LinkedAccounts later = server.at(NOW.plus(Duration.ofDays(20)));
        later.seen(ann, "ann", ip("203.0.113.7"));
        assertEquals(List.of(bob), ids(later.of(ann)));
        LinkedAccounts muchLater = server.at(NOW.plus(Duration.ofDays(31)));
        assertEquals(List.of(), muchLater.of(ann), "bob was last there 31 days ago");
        muchLater.prune();
        assertEquals(List.of(), ids(server.at(NOW).of(cid)));
        assertEquals(1, stored(server));
    }

    private static int stored(Server server) throws Exception {
        try (Connection c = server.ledger().connection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM econguard_addresses")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void nothingIsStoredWhileOffAndNoKeyIsMade() throws Exception {
        Server server = server("a", null);
        server.config().set("linked-accounts.enabled", false);
        server.at(NOW).seen(ann, "ann", ip("203.0.113.7"));
        assertEquals(0, stored(server));
        assertFalse(Files.exists(dir.resolve("a/address-key.txt")));
    }

    @Test
    void aCrowdedConnectionLinksNobody() throws Exception {
        Server server = server("a", null);
        server.config().set("linked-accounts.max-accounts-per-address", 2);
        LinkedAccounts linked = server.at(NOW);
        linked.seen(ann, "ann", ip("203.0.113.7"));
        linked.seen(bob, "bob", ip("203.0.113.7"));
        assertEquals(List.of(bob), ids(linked.of(ann)));
        linked.seen(cid, "cid", ip("203.0.113.7"));
        assertEquals(List.of(), linked.of(ann));
    }

    @Test
    void localAddressesDoNotCountAndIpv6CountsByNetwork() throws Exception {
        AddressKey key = AddressKey.fromFile(dir.resolve("key.txt"));
        for (String local : List.of("127.0.0.1", "10.1.2.3", "192.168.1.4", "100.64.3.2", "::1", "fd00::1",
                "::ffff:10.0.0.1", "fe80::1")) {
            assertNull(key.hash(ip(local)), local);
        }
        assertEquals(key.hash(ip("2001:db8:1:2::1")), key.hash(ip("2001:db8:1:2:ffff::9")));
        assertNotEquals(key.hash(ip("2001:db8:1:2::1")), key.hash(ip("2001:db8:1:3::1")));
        assertFalse(key.hash(ip("203.0.113.7")).contains("203"));
        assertEquals(key.fingerprint(), AddressKey.fromFile(dir.resolve("key.txt")).fingerprint());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "EG_TEST_MYSQL_PORT", matches = "[0-9]+")
    void serversSharingADatabaseNeedTheSameKey() throws Exception {
        String database = "sdb_egtest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String url = "jdbc:mysql://127.0.0.1:" + System.getenv("EG_TEST_MYSQL_PORT") + "/";
        try (Connection c = DriverManager.getConnection(url, env("EG_TEST_MYSQL_USER", "root"),
                env("EG_TEST_MYSQL_PASSWORD", "")); Statement st = c.createStatement()) {
            st.executeUpdate("CREATE DATABASE " + database);
        }
        Server a = server("a", database);
        Server b = server("b", database);
        LinkedAccounts onA = a.at(NOW);
        LinkedAccounts onB = b.at(NOW);
        onA.seen(ann, "ann", ip("203.0.113.7"));
        onB.seen(bob, "bob", ip("203.0.113.7"));
        assertEquals(1, stored(a), "b has another key, so it stores nothing");

        Files.copy(dir.resolve("a/address-key.txt"), dir.resolve("b/address-key.txt"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        onB.reload();
        onB.seen(bob, "bob", ip("203.0.113.7"));
        assertEquals(List.of(bob), ids(onA.of(ann)));
        assertEquals(List.of(ann), ids(onB.of(bob)));
    }
}
