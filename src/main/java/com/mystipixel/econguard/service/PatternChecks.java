package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.CoopBank;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.util.Text;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Patterns that only show over several payments, looked up in the ledger, so they cover every server sharing
 * it and survive a restart. All can have an innocent reason: they alert staff and never raise a flag. Called
 * on the main thread; the ledger is read on {@code checks}.
 */
final class PatternChecks {

    /** Tells whether an account is young, on the main thread, once that is known. */
    interface Ages {
        void whenKnown(UUID player, java.util.function.Consumer<Boolean> young);
    }

    /**
     * What reached {@code player} on {@code profile}; the profiles are null when unknown.
     *
     * @param kind what one alert covers for a while: a small payment must not hide a large one, or other items
     */
    record Received(UUID player, String name, String profile, UUID giver, String giverName, String giverProfile,
                    String source, String what, String kind) {
    }

    private static final long HOUR = 3600L;
    // the largest givers; a player paid by more than this is looked at by them alone
    private static final int MAX_GIVERS = 50;

    private final JavaPlugin plugin;
    private final Ledger ledger;
    private final Alerter alerter;
    private final MessageManager messages;
    private final SkyblockProfiles profiles;
    private final Clock clock;
    private final Executor checks;
    private final Ages ages;
    private final Set<String> waiting = ConcurrentHashMap.newKeySet();
    // when each pattern was last announced, by receiver or pair; main thread only
    private final Map<String, Long> announced = new HashMap<>();

    PatternChecks(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages,
                  SkyblockProfiles profiles, Clock clock, Executor checks, Ages ages) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.alerter = alerter;
        this.messages = messages;
        this.profiles = profiles;
        this.clock = clock;
        this.checks = checks;
        this.ages = ages;
    }

    /** A player received something from another: several young accounts may be paying the same one. */
    void paid(MoneyEvent event) {
        if (!event.hasCounterparty() || !plugin.getConfig().getBoolean("detection.many-payers.enabled", true)) {
            return;
        }
        int payers = Math.max(2, plugin.getConfig().getInt("detection.many-payers.payers", 4));
        double threshold = plugin.getConfig().getDouble("detection.many-payers.threshold", 50_000_000.0);
        long hours = hours("detection.many-payers.window-hours", 24);
        String key = "payers:" + event.player();
        if (!(threshold > 0) || recently(key, hours, event.player(), null)) {
            return;
        }
        ages.whenKnown(event.counterparty(), young -> {
            if (young) {
                long since = since(hours, event.player(), null);
                read(key, () -> ledger.givers(event.player(), since),
                        givers -> countYoung(event, key, givers, payers, threshold, hours));
            }
        });
    }

    private void countYoung(MoneyEvent event, String key, List<Ledger.Payer> givers, int payers, double threshold,
                            long hours) {
        if (givers.size() < payers) {
            return;
        }
        List<Ledger.Payer> asked = givers.subList(0, Math.min(MAX_GIVERS, givers.size()));
        List<Ledger.Payer> young = new ArrayList<>();
        int[] left = {asked.size()};
        for (Ledger.Payer giver : asked) {
            ages.whenKnown(giver.uuid(), isYoung -> {
                if (isYoung) {
                    young.add(giver);
                }
                if (--left[0] > 0) {
                    return;
                }
                double total = young.stream().mapToDouble(Ledger.Payer::amount).sum();
                if (young.size() >= payers && total >= threshold && !recently(key, hours, event.player(), null)) {
                    announce(key, since(hours, event.player(), null), messages.get("alerts.many-payers",
                            "player", name(event.playerName()), "count", String.valueOf(young.size()),
                            "amount", money(total), "hours", String.valueOf(hours)));
                }
            });
        }
    }

    /** An Ironman profile got something it did not earn itself. */
    void received(Received received) {
        boolean own = received.player().equals(received.giver());
        if (received.giver() == null || received.profile() == null
                || own && (received.giverProfile() == null || received.giverProfile().equalsIgnoreCase(received.profile()))
                || !plugin.getConfig().getBoolean("detection.ironman-gains.enabled", true)) {
            return;
        }
        String key = "ironman:" + received.giver() + ">" + received.profile() + ":" + received.kind();
        long since = now() - ironmanRepeat();
        if (announcedSince(key, since)) {
            return;
        }
        profiles.ifIronman(received.player(), received.profile(), () -> {
            if (announcedSince(key, since)) {
                return;
            }
            String[] values = {"player", name(received.name()), "what", received.what(),
                    "counterparty", name(received.giverName()), "source", Text.literal(received.source())};
            announce(key, since, own ? messages.get("alerts.ironman-gain-own", values)
                    : messages.get("alerts.ironman-gain", values));
        });
    }

    private long ironmanRepeat() {
        return 60L * Math.max(1L, plugin.getConfig().getLong("detection.ironman-gains.repeat-minutes", 60L));
    }

    /** A coop member took out what others had put in: normal in a coop, so staff only hear of large totals. */
    void coopShare(MoneyEvent event) {
        coopSharesOfYoung(event);
        double threshold = plugin.getConfig().getDouble("detection.counterparty.threshold", 500_000_000.0);
        if (!(threshold > 0) || !plugin.getConfig().getBoolean("detection.counterparty.enabled", true)) {
            return;
        }
        long minutes = Math.max(1L, plugin.getConfig().getLong("detection.counterparty.window-minutes", 60L));
        UUID player = event.player();
        UUID depositor = event.counterparty();
        String key = "coop:" + depositor + ">" + player;
        long since = Math.max(now() - minutes * 60L,
                Math.max(ledger.clearedAt(player), ledger.clearedAt(depositor)) + 1);
        if (announcedSince(key, since)) {
            return;
        }
        read(key, () -> ledger.coopShares(player, depositor, since), total -> {
            if (total >= threshold && !announcedSince(key, since)) {
                announce(key, since, messages.get("alerts.coop-bank", "player", name(event.playerName()),
                        "counterparty", name(event.counterpartyName()), "amount", money(total),
                        "minutes", String.valueOf(minutes)));
            }
        });
    }

    // a new account that would be flagged for this much from anywhere else, whoever put it in
    private void coopSharesOfYoung(MoneyEvent event) {
        double threshold = plugin.getConfig().getDouble("detection.young-incoming-transfer", 50_000_000.0);
        long minutes = Math.max(1L, plugin.getConfig().getLong("detection.velocity.window-minutes", 30L));
        UUID player = event.player();
        String key = "coop-young:" + player;
        long since = Math.max(now() - minutes * 60L, ledger.clearedAt(player) + 1);
        if (!(threshold > 0) || announcedSince(key, since)) {
            return;
        }
        ages.whenKnown(player, young -> {
            if (!young) {
                return;
            }
            read(key, () -> ledger.coopShares(player, null, since), total -> {
                if (total >= threshold && !announcedSince(key, since)) {
                    announce(key, since, messages.get("alerts.coop-bank-young", "player", name(event.playerName()),
                            "amount", money(total), "minutes", String.valueOf(minutes)));
                }
            });
        });
    }

    // once per window, whichever server sharing the ledger sees it first, also after a restart
    private void announce(String key, long since, String message) {
        announced.put(key, now());
        try {
            checks.execute(() -> {
                if (ledger.claimAlert(key, now(), since) && plugin.isEnabled()) {
                    try {
                        plugin.getServer().getScheduler().runTask(plugin, () -> alerter.alert(message));
                    } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                        // shutting down
                    }
                }
            });
        } catch (RejectedExecutionException busy) {
            announced.remove(key); // the next payment tries again
        }
    }

    /** Two players finished a trade or a sale: the same items may be going back and forth while money stays. */
    void dealt(UUID a, String aName, UUID b, String bName) {
        if (a == null || b == null || a.equals(b)
                || !plugin.getConfig().getBoolean("detection.returned-items.enabled", true)) {
            return;
        }
        double threshold = plugin.getConfig().getDouble("detection.returned-items.threshold", 50_000_000.0);
        long hours = hours("detection.returned-items.window-hours", 48);
        String key = "items:" + (a.compareTo(b) < 0 ? a + ":" + b : b + ":" + a);
        if (!(threshold > 0) || recently(key, hours, a, b)) {
            return;
        }
        long since = since(hours, a, b);
        read(key, () -> ledger.exchanged(a, b, since), rows -> {
            double net = 0;
            Set<String> toA = new HashSet<>();
            Set<String> toB = new HashSet<>();
            for (Ledger.Row row : rows) {
                if (CoopBank.isUncountedShare(row.event())) {
                    continue; // the coop's money, not paid by one to the other
                }
                boolean received = row.event().player().equals(a);
                if (row.items()) {
                    (received ? toA : toB).addAll(items(row.event().item()));
                } else {
                    net += received ? row.event().amount() : -row.event().amount();
                }
            }
            toA.retainAll(toB);
            if (toA.isEmpty() || Math.abs(net) < threshold || recently(key, hours, a, b)) {
                return;
            }
            announce(key, since, messages.get("alerts.returned-items", "player", name(net > 0 ? aName : bName),
                    "counterparty", name(net > 0 ? bName : aName), "amount", money(Math.abs(net)),
                    "item", Text.literal(toA.iterator().next()), "hours", String.valueOf(hours)));
        });
    }

    private static final java.util.regex.Pattern ITEM = java.util.regex.Pattern.compile("(?:^|[\\s\\[])\\d+x ([^\"{\\[\\],]+)");

    /**
     * The kinds of item in a text such as {@code 1x ELYTRA "Wings" {UNBREAKING 3}, 1x CHEST [contains: 3x STONE]}:
     * elytra, chest and stone. Names and enchantments are left out, because an anvil changes them and not
     * every plugin reports them. A text without amounts is one item.
     */
    static Set<String> items(String text) {
        Set<String> items = new HashSet<>();
        if (text != null) {
            String plain = Text.strip(text);
            java.util.regex.Matcher found = ITEM.matcher(plain.replaceAll("\"[^\"]*\"", "\""));
            while (found.find()) {
                items.add(found.group(1).strip().toLowerCase(Locale.ROOT));
            }
            if (items.isEmpty() && !plain.isBlank()) {
                items.add(plain.strip().toLowerCase(Locale.ROOT));
            }
        }
        return items;
    }

    // one lookup waiting per receiver or pair; what is recorded after it started gets another
    private <T> void read(String key, java.util.function.Supplier<T> query, java.util.function.Consumer<T> then) {
        if (!waiting.add(key)) {
            return;
        }
        try {
            checks.execute(() -> {
                waiting.remove(key);
                try {
                    T found = query.get();
                    if (plugin.isEnabled()) {
                        plugin.getServer().getScheduler().runTask(plugin, () -> then.accept(found));
                    }
                } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                    // shutting down
                }
            });
        } catch (RejectedExecutionException busy) {
            waiting.remove(key);
        }
    }

    /** Forgets what was announced longer ago than any window. */
    void sweep() {
        long oldest = now() - Math.max(ironmanRepeat(), Math.max(
                60L * Math.max(plugin.getConfig().getLong("detection.counterparty.window-minutes", 60L),
                        plugin.getConfig().getLong("detection.velocity.window-minutes", 30L)),
                HOUR * Math.max(hours("detection.many-payers.window-hours", 24),
                        hours("detection.returned-items.window-hours", 48))));
        announced.values().removeIf(time -> time < oldest);
    }

    // announced already for this window; a clear by staff starts it over
    private boolean recently(String key, long hours, UUID first, UUID second) {
        return announcedSince(key, since(hours, first, second));
    }

    private boolean announcedSince(String key, long since) {
        Long last = announced.get(key);
        return last != null && last >= since;
    }

    private long since(long hours, UUID first, UUID second) {
        return Math.max(now() - hours * HOUR, Math.max(ledger.clearedAt(first), ledger.clearedAt(second)) + 1);
    }

    private long hours(String path, long fallback) {
        return Math.max(1L, plugin.getConfig().getLong(path, fallback));
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }

    private String money(double amount) {
        return Text.money(amount, plugin.getConfig().getString("currency-symbol", "$"));
    }

    private static String name(String name) {
        return Text.literal(name == null ? "Unknown" : name);
    }
}
