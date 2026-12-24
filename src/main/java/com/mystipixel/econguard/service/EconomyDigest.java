package com.mystipixel.econguard.service;

import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.util.Text;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The economy report as text, for {@code /econguard economy} and the daily Discord message. */
public final class EconomyDigest {

    static final int TOP = 5;
    private static final int MAX_DAY_LINES = 14;
    // the last payments of the day reach the database about a second after midnight, on every server
    private static final LocalTime SEND_AFTER = LocalTime.of(0, 5);

    private final JavaPlugin plugin;
    private final Ledger ledger;
    private final MessageManager messages;
    private final DiscordWebhook webhook;
    private final Clock clock;

    public EconomyDigest(JavaPlugin plugin, Ledger ledger, MessageManager messages, DiscordWebhook webhook,
                         Clock clock) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.messages = messages;
        this.webhook = webhook;
        this.clock = clock;
    }

    /** The report on the last {@code days} days, today included, as uncoloured templates. Blocks. */
    public List<String> report(int days) {
        LocalDate today = LocalDate.now(clock);
        LocalDate from = today.minusDays(days - 1L);
        EconomyReport report = read(from, today);
        if (report == null || report.empty()) {
            return List.of(messages.get("economy.empty"));
        }
        List<String> lines = new ArrayList<>();
        lines.add(messages.get("economy.header", "from", from.toString(), "to", today.toString()));
        lines.addAll(body(report));
        if (days > 1 && days <= MAX_DAY_LINES) {
            lines.add(messages.get("economy.by-day"));
            for (Map.Entry<LocalDate, Double> day : report.netByDay().entrySet()) {
                lines.add(messages.get("economy.day", "day", day.getKey().toString(), "amount", signed(day.getValue())));
            }
        }
        return lines;
    }

    /**
     * Sends yesterday's report to Discord when {@code economy.daily-digest} is on and no server has sent it
     * yet. Call every few minutes from an async task.
     */
    public void sendIfDue() {
        if (!plugin.getConfig().getBoolean("economy.daily-digest", false) || !webhook.enabled()
                || LocalTime.now(clock).isBefore(SEND_AFTER)) {
            return;
        }
        LocalDate yesterday = LocalDate.now(clock).minusDays(1);
        EconomyReport report = ledger.digestSent(yesterday) ? null : read(yesterday, yesterday);
        // claimed before it goes out, so servers sharing the database send it once between them
        if (report == null || report.empty() || !ledger.claimDigest(yesterday)) {
            return;
        }
        List<String> lines = new ArrayList<>();
        lines.add(messages.get("economy.digest-header", "day", yesterday.toString()));
        lines.addAll(body(report));
        webhook.send(Text.strip(String.join("\n", lines)));
    }

    // null when the totals could not be read, which is not the same as a day without money
    private EconomyReport read(LocalDate from, LocalDate to) {
        List<com.mystipixel.econguard.data.EconomyTotals.Day> days = ledger.economy(from, to);
        return days == null ? null : EconomyReport.of(days, plugin.getConfig().getStringList("economy.own-money"));
    }

    private List<String> body(EconomyReport report) {
        List<String> lines = new ArrayList<>();
        lines.add(messages.get("economy.created", "amount", money(report.totalCreated())));
        lines.addAll(top(report.created()));
        lines.add(messages.get("economy.removed", "amount", money(report.totalRemoved())));
        lines.addAll(top(report.removed()));
        lines.add(messages.get("economy.net", "amount", signed(report.totalCreated() - report.totalRemoved())));
        lines.add(messages.get("economy.between-players", "amount", money(report.betweenPlayers())));
        lines.removeIf(String::isBlank);
        return lines;
    }

    private List<String> top(List<EconomyReport.Line> all) {
        List<String> lines = new ArrayList<>();
        for (EconomyReport.Line line : all.subList(0, Math.min(TOP, all.size()))) {
            String source = Text.literal(line.source());
            lines.add(line.fees()
                    ? messages.get("economy.fees", "source", source, "amount", money(line.amount()))
                    : messages.get("economy.line", "source", source, "action", Text.literal(line.action()),
                            "amount", money(line.amount()), "count", String.valueOf(line.count())));
        }
        if (all.size() > TOP) {
            double rest = all.subList(TOP, all.size()).stream().mapToDouble(EconomyReport.Line::amount).sum();
            lines.add(messages.get("economy.rest", "count", String.valueOf(all.size() - TOP), "amount", money(rest)));
        }
        return lines;
    }

    private String money(double amount) {
        return Text.money(amount, plugin.getConfig().getString("currency-symbol", "$"));
    }

    private String signed(double amount) {
        return (amount < 0 ? "-" : "+") + money(Math.abs(amount));
    }
}
