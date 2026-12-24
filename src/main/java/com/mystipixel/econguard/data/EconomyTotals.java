package com.mystipixel.econguard.data;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Sources;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Money per day, source and action, added up as the ledger rows are written: the ledger itself is pruned,
 * so it cannot answer what a week looked like. Each server adds to rows of its own, so servers sharing a
 * database hardly ever wait for each other here.
 */
public final class EconomyTotals {

    /**
     * One day of one kind of movement, over every server.
     *
     * @param transfer another player was on the other side
     */
    public record Day(LocalDate day, String source, String action, boolean transfer,
                      double in, double out, long inCount, long outCount) {
    }

    private record Key(String day, String source, String action, boolean transfer) implements Comparable<Key> {
        @Override
        public int compareTo(Key other) {
            int order = day.compareTo(other.day);
            order = order != 0 ? order : source.compareTo(other.source);
            order = order != 0 ? order : action.compareTo(other.action);
            return order != 0 ? order : Boolean.compare(transfer, other.transfer);
        }
    }

    static final int KEEP_DAYS = 400;

    private EconomyTotals() {
    }

    static void createTables(Connection connection, boolean mysql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS econguard_daily (
                        day VARCHAR(10) NOT NULL,
                        server_id VARCHAR(64) NOT NULL,
                        source VARCHAR(32) NOT NULL,
                        action VARCHAR(64) NOT NULL,
                        transfer INTEGER NOT NULL,
                        money_in DOUBLE NOT NULL,
                        money_out DOUBLE NOT NULL,
                        count_in BIGINT NOT NULL,
                        count_out BIGINT NOT NULL,
                        PRIMARY KEY (day, server_id, source, action, transfer)
                    )""" + (mysql ? " DEFAULT CHARSET=utf8mb4" : ""));
            statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS econguard_digest (day VARCHAR(10) NOT NULL PRIMARY KEY)");
        }
    }

    /** Adds money rows to their day. Call in the transaction that writes them. */
    static void add(Connection connection, boolean mysql, String serverId, List<MoneyEvent> events, List<Long> times)
            throws SQLException {
        Map<Key, double[]> totals = new TreeMap<>();
        for (int i = 0; i < events.size(); i++) {
            MoneyEvent event = events.get(i);
            // the same casing on every server and day, as the database may compare without it
            Key key = new Key(day(times.get(i)).toString(), label(event.source(), Sources.OTHER, 32),
                    label(event.action(), "transaction", 64), event.hasCounterparty());
            double[] sum = totals.computeIfAbsent(key, k -> new double[4]);
            sum[event.incoming() ? 0 : 1] += event.amount();
            sum[event.incoming() ? 2 : 3]++;
        }
        if (totals.isEmpty()) {
            return;
        }
        String upsert = """
                INSERT INTO econguard_daily (money_in, money_out, count_in, count_out,
                                             day, server_id, source, action, transfer)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + (mysql ? """
                ON DUPLICATE KEY UPDATE money_in = money_in + VALUES(money_in), money_out = money_out + VALUES(money_out),
                    count_in = count_in + VALUES(count_in), count_out = count_out + VALUES(count_out)""" : """
                ON CONFLICT (day, server_id, source, action, transfer) DO UPDATE SET
                    money_in = money_in + excluded.money_in, money_out = money_out + excluded.money_out,
                    count_in = count_in + excluded.count_in, count_out = count_out + excluded.count_out""");
        try (PreparedStatement statement = connection.prepareStatement(upsert)) {
            for (Map.Entry<Key, double[]> entry : totals.entrySet()) {
                bind(statement, serverId, entry.getKey(), entry.getValue());
                statement.executeUpdate();
            }
        }
    }

    private static void bind(PreparedStatement statement, String serverId, Key key, double[] sum) throws SQLException {
        statement.setDouble(1, sum[0]);
        statement.setDouble(2, sum[1]);
        statement.setLong(3, (long) sum[2]);
        statement.setLong(4, (long) sum[3]);
        statement.setString(5, key.day());
        statement.setString(6, serverId);
        statement.setString(7, key.source());
        statement.setString(8, key.action());
        statement.setInt(9, key.transfer() ? 1 : 0);
    }

    static List<Day> read(Connection connection, LocalDate from, LocalDate to) throws SQLException {
        List<Day> days = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT day, source, action, transfer, SUM(money_in), SUM(money_out), SUM(count_in), SUM(count_out)
                FROM econguard_daily WHERE day >= ? AND day <= ?
                GROUP BY day, source, action, transfer""")) {
            select.setString(1, from.toString());
            select.setString(2, to.toString());
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    days.add(new Day(LocalDate.parse(rs.getString(1)), rs.getString(2), rs.getString(3),
                            rs.getInt(4) != 0, rs.getDouble(5), rs.getDouble(6), rs.getLong(7), rs.getLong(8)));
                }
            }
        }
        return days;
    }

    static void prune(Connection connection, LocalDate today) throws SQLException {
        for (String table : List.of("econguard_daily", "econguard_digest")) {
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table + " WHERE day < ?")) {
                delete.setString(1, today.minusDays(KEEP_DAYS).toString());
                delete.executeUpdate();
            }
        }
    }

    /** The day a ledger time belongs to, in the server's own time zone. */
    public static LocalDate day(long epochSecond) {
        return Instant.ofEpochSecond(epochSecond).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private static String label(String value, String fallback, int max) {
        String label = value == null || value.isBlank() ? fallback : value.trim().toLowerCase(Locale.ROOT);
        return Ledger.fit(label, max);
    }
}
