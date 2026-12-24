package com.mystipixel.econguard.service;

import com.mystipixel.econguard.data.EconomyTotals;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What a run of days did to the money supply: what the server paid out (faucets) against what it took
 * out (sinks), and what only moved between players.
 *
 * @param created what the server paid players, by source and action, largest first
 * @param removed what players paid the server, by source and action, largest first
 * @param betweenPlayers what players received from each other
 * @param held what players paid each other less what arrived: a bid on an auction still running, a sale not
 *             collected yet, a tax nobody reported. Negative when more of it arrived in these days than was
 *             paid. Not part of the net change, since most of it reaches a player later
 * @param netByDay created less removed, for each day with any movement
 */
public record EconomyReport(List<Line> created, List<Line> removed, double betweenPlayers, double held,
                            Map<LocalDate, Double> netByDay) {

    private static final String REFUND = "-refund";

    public record Line(String source, String action, double amount, long count) {
    }

    /** @param ownMoney {@code source/action} patterns, {@code *} for anything, that only move a player's own money */
    public static EconomyReport of(List<EconomyTotals.Day> rows, Collection<String> ownMoney) {
        List<String[]> ignored = patterns(ownMoney);
        List<EconomyTotals.Day> counted = rows.stream()
                .filter(row -> !matches(ignored, row.source(), row.action())).toList();
        Set<String> sinks = new HashSet<>();
        for (EconomyTotals.Day row : counted) {
            if (!row.transfer() && row.out() > 0) {
                sinks.add(row.source() + "/" + row.action());
            }
        }
        Map<String, Line> created = new HashMap<>();
        Map<String, Line> removed = new HashMap<>();
        Map<LocalDate, Double> net = new TreeMap<>();
        double between = 0;
        double held = 0;
        for (EconomyTotals.Day row : counted) {
            if (row.transfer()) {
                between += row.in();
                held += row.out() - row.in();
                continue;
            }
            double in = row.in();
            if (in > 0 && row.action().endsWith("refund")) {
                String refunded = row.action().endsWith(REFUND)
                        ? row.action().substring(0, row.action().length() - REFUND.length()) : "";
                if (sinks.contains(row.source() + "/" + refunded)) {
                    // paid to the server and given back: that much less was spent
                    add(removed, row.source(), refunded, -in, 0);
                    net.merge(row.day(), in, Double::sum);
                } else {
                    // paid to a player and given back, like an outbid player's bid
                    held -= in;
                }
                in = 0;
            }
            if (in > 0) {
                add(created, row.source(), row.action(), in, row.inCount());
            }
            if (row.out() > 0) {
                add(removed, row.source(), row.action(), row.out(), row.outCount());
            }
            if (in > 0 || row.out() > 0) {
                net.merge(row.day(), in - row.out(), Double::sum);
            }
        }
        return new EconomyReport(sorted(created), sorted(removed), between, Math.abs(held) < 0.01 ? 0 : held, net);
    }

    public boolean empty() {
        return created.isEmpty() && removed.isEmpty() && betweenPlayers == 0 && held == 0;
    }

    public double totalCreated() {
        return created.stream().mapToDouble(Line::amount).sum();
    }

    public double totalRemoved() {
        return removed.stream().mapToDouble(Line::amount).sum();
    }

    private static void add(Map<String, Line> lines, String source, String action, double amount, long count) {
        lines.merge(source + "/" + action, new Line(source, action, amount, count),
                (a, b) -> new Line(source, action, a.amount() + b.amount(), a.count() + b.count()));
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
