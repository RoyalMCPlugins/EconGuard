package com.mystipixel.econguard.service;

import com.mystipixel.econguard.data.EconomyTotals;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a run of days did to the money supply: what the server paid out (faucets) against what it took
 * out (sinks), and what only moved between players.
 *
 * @param created what the server paid players, by source and action, largest first
 * @param removed what players paid the server, by source and action, largest first; the part of a payment
 *                between players that never reached the receiver counts here as that source's fees
 * @param betweenPlayers what players paid each other
 * @param netByDay created less removed, for each day with any movement
 */
public record EconomyReport(List<Line> created, List<Line> removed, double betweenPlayers,
                            Map<LocalDate, Double> netByDay) {

    /** @param fees not an action of its own, but what went missing between payer and receiver */
    public record Line(String source, String action, double amount, long count, boolean fees) {
    }

    /** @param ownMoney {@code source/action} patterns, {@code *} for anything, that only move a player's own money */
    public static EconomyReport of(List<EconomyTotals.Day> rows, Collection<String> ownMoney) {
        List<String[]> ignored = patterns(ownMoney);
        Map<String, Line> created = new HashMap<>();
        Map<String, Line> removed = new HashMap<>();
        Map<LocalDate, Double> net = new TreeMap<>();
        // source -> {paid by players to players, received, returned}
        Map<String, double[]> transfers = new TreeMap<>();
        Map<String, Map<LocalDate, Double>> missing = new HashMap<>();
        double between = 0;
        for (EconomyTotals.Day row : rows) {
            if (matches(ignored, row.source(), row.action())) {
                continue;
            }
            // a returned bid: it was paid to a player when it was placed, so it comes off that
            boolean refund = !row.transfer() && row.in() > 0 && row.action().endsWith("refund");
            if (row.transfer() || refund) {
                double[] sum = transfers.computeIfAbsent(row.source(), s -> new double[3]);
                sum[0] += row.transfer() ? row.out() : 0;
                sum[1] += row.transfer() ? row.in() : 0;
                sum[2] += refund ? row.in() : 0;
                missing.computeIfAbsent(row.source(), s -> new HashMap<>())
                        .merge(row.day(), row.out() - row.in(), Double::sum);
                continue;
            }
            if (row.in() > 0) {
                add(created, row, row.in(), row.inCount());
            }
            if (row.out() > 0) {
                add(removed, row, row.out(), row.outCount());
            }
            net.merge(row.day(), row.in() - row.out(), Double::sum);
        }
        for (Map.Entry<String, double[]> entry : transfers.entrySet()) {
            double[] sum = entry.getValue();
            between += sum[1] > 0 ? sum[1] : Math.max(0, sum[0] - sum[2]);
            double fees = sum[0] - sum[2] - sum[1];
            // only when both sides are reported; a bid still running shows here until its auction ends
            if (sum[0] > 0 && sum[1] > 0 && fees >= 0.01) {
                removed.put(entry.getKey() + "/fees", new Line(entry.getKey(), "", fees, 0, true));
                missing.get(entry.getKey()).forEach((day, amount) -> net.merge(day, -amount, Double::sum));
            }
        }
        return new EconomyReport(sorted(created), sorted(removed), between, net);
    }

    public boolean empty() {
        return created.isEmpty() && removed.isEmpty() && betweenPlayers == 0;
    }

    public double totalCreated() {
        return created.stream().mapToDouble(Line::amount).sum();
    }

    public double totalRemoved() {
        return removed.stream().mapToDouble(Line::amount).sum();
    }

    private static void add(Map<String, Line> lines, EconomyTotals.Day row, double amount, long count) {
        lines.merge(row.source() + "/" + row.action(), new Line(row.source(), row.action(), amount, count, false),
                (a, b) -> new Line(a.source(), a.action(), a.amount() + b.amount(), a.count() + b.count(), false));
    }

    private static List<Line> sorted(Map<String, Line> lines) {
        List<Line> out = new ArrayList<>(lines.values());
        out.sort(Comparator.comparingDouble(Line::amount).reversed().thenComparing(Line::source)
                .thenComparing(Line::action));
        return List.copyOf(out);
    }

    private static List<String[]> patterns(Collection<String> texts) {
        List<String[]> out = new ArrayList<>();
        for (String text : texts) {
            String[] parts = text.trim().toLowerCase(Locale.ROOT).split("/", 2);
            out.add(new String[]{parts[0], parts.length > 1 ? parts[1] : "*"});
        }
        return out;
    }

    private static boolean matches(List<String[]> patterns, String source, String action) {
        String s = source.toLowerCase(Locale.ROOT);
        String a = action.toLowerCase(Locale.ROOT);
        for (String[] pattern : patterns) {
            if (fits(pattern[0], s) && fits(pattern[1], a)) {
                return true;
            }
        }
        return false;
    }

    private static boolean fits(String pattern, String value) {
        return pattern.endsWith("*") ? value.startsWith(pattern.substring(0, pattern.length() - 1))
                : pattern.equals(value);
    }
}
