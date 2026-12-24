package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anti-abuse analysis, run on the main thread for each {@link MoneyEvent}. Wealth alone isn't suspicious:
 * the signals target money that arrives fast on young accounts, and money funneled repeatedly between
 * the same two accounts.
 */
public final class AbuseMonitor {
    private record Sample(long time, double amount) {
    }

    private record AccountAge(long firstPlayed, long playtimeTicks) {
    }

    private static final int AGE_CACHE_SIZE = 10_000;

    private final JavaPlugin plugin;
    private final Ledger ledger;
    private final Alerter alerter;
    private final MessageManager messages;
    // "uuid:type" flags whose save is still in flight, so a burst of events can't write the same flag twice.
    private final Set<String> pendingFlags = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Deque<Sample>> velocityWindows = new ConcurrentHashMap<>();
    private final Map<String, Deque<Sample>> pairWindows = new ConcurrentHashMap<>();
    // Offline accounts only (online players are read live). Filled on quit and by an async read, since
    // an OfflinePlayer lookup reads playerdata and stats files from disk.
    private final Map<UUID, AccountAge> offlineAges = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, AccountAge> eldest) {
                    return size() > AGE_CACHE_SIZE;
                }
            });
    // offline payees whose age is being read, with the checks that wait for it; main thread only
    private final Map<UUID, List<Runnable>> waitingForAge = new java.util.HashMap<>();
    private static final int MAX_WAITING_PER_PLAYER = 256;

    private final Clock clock;

    // Cross-server window checks: a few threads and a bounded queue, so a burst of payments can't start a
    // thread or a query each. A check dropped when the queue is full runs again with the next payment.
    private final java.util.concurrent.Executor checks;
    private final Set<String> checking = ConcurrentHashMap.newKeySet();

    public AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages) {
        this(plugin, ledger, alerter, messages, Clock.systemUTC(), checkPool());
    }

    // tests: checks run inline
    AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages, Clock clock) {
        this(plugin, ledger, alerter, messages, clock, Runnable::run);
    }

    AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages, Clock clock,
                 java.util.concurrent.Executor checks) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.alerter = alerter;
        this.messages = messages;
        this.clock = clock;
        this.checks = checks;
    }

    private static java.util.concurrent.ThreadPoolExecutor checkPool() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(2, 2,
                30L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(256),
                runnable -> {
                    Thread thread = new Thread(runnable, "EconGuard-window-check");
                    thread.setDaemon(true);
                    return thread;
                },
                (dropped, executor) -> {
                    throw new java.util.concurrent.RejectedExecutionException("window checks are busy");
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Stops the cross-server checks. Call on disable. */
    public void close() {
        if (checks instanceof java.util.concurrent.ExecutorService pool) {
            pool.shutdownNow();
        }
    }

    public void analyze(MoneyEvent event) {
        long now = clock.instant().getEpochSecond();
        String symbol = plugin.getConfig().getString("currency-symbol", "$");

        double largeThreshold = plugin.getConfig().getDouble("detection.large-transaction", 100_000_000.0);
        if (largeThreshold > 0 && event.amount() >= largeThreshold) {
            String party = event.hasCounterparty()
                    ? messages.get("alerts.large-transaction-party", "counterparty", safe(event.counterpartyName())) : "";
            alerter.alert(messages.get("alerts.large-transaction", "player", safe(event.playerName()),
                    "action", event.action(), "amount", Text.money(event.amount(), symbol),
                    "source", event.source(), "party", party));
        }

        if (!event.incoming()) {
            return;
        }
        AccountAge age = knownAge(event.player());
        if (age == null) {
            // An offline player whose age is not cached yet: guessing "young" flagged veterans whose
            // auction sold while they were away. Run these checks once the age has been read.
            whenAgeLoaded(event.player(), () -> incomingChecks(event, now, symbol, isYoung(knownAge(event.player()))));
            return;
        }
        incomingChecks(event, now, symbol, isYoung(age));
    }

    /** Announces a large gain in item value where item value is kept out of the money checks. */
    public void itemGain(MoneyEvent received, double gain) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        alerter.alert(messages.get("alerts.item-gain", "player", safe(received.playerName()),
                "amount", Text.money(gain, symbol), "counterparty", safe(received.counterpartyName()),
                "source", received.source()));
    }

    /**
     * A young account paid a large sum for items worth about as much. Not flagged, since the sale is fair
     * on its face, but announced: the items may have come from the buyer in the first place.
     */
    public void youngSale(MoneyEvent coins, double itemsWorth) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        Runnable alert = () -> {
            if (isYoung(knownAge(coins.player()))) {
                alerter.alert(messages.get("alerts.young-sale", "player", safe(coins.playerName()),
                        "amount", Text.money(coins.amount(), symbol), "worth", Text.money(itemsWorth, symbol),
                        "counterparty", safe(coins.counterpartyName()), "source", coins.source()));
            }
        };
        if (knownAge(coins.player()) == null) {
            whenAgeLoaded(coins.player(), alert);
            return;
        }
        alert.run();
    }

    /**
     * A young account handed several items nobody can price, giving no items back: announced for staff
     * to look at with what it paid, never flagged, since no value is known.
     */
    public void unpricedItems(UUID receiver, String receiverName, String giverName, int stacks, String source,
                              double paid) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        Runnable alert = () -> {
            if (isYoung(knownAge(receiver))) {
                alerter.alert(messages.get("alerts.unpriced-items", "player", safe(receiverName),
                        "count", String.valueOf(stacks), "counterparty", safe(giverName), "source", source,
                        "paid", Text.money(paid, symbol)));
            }
        };
        if (knownAge(receiver) == null) {
            whenAgeLoaded(receiver, alert);
            return;
        }
        alert.run();
    }

    private void incomingChecks(MoneyEvent event, long now, String symbol, boolean young) {

        double youngIncoming = plugin.getConfig().getDouble("detection.young-incoming-transfer", 50_000_000.0);
        if (young && event.hasCounterparty() && youngIncoming > 0 && event.amount() >= youngIncoming) {
            String amount = Text.money(event.amount(), symbol);
            String counterparty = safe(event.counterpartyName());
            raise(event.player(), event.playerName(), "young-incoming",
                    "New account received " + amount + " from " + counterparty + " via " + event.source(),
                    messages.get("reasons.young-incoming", "amount", amount, "counterparty", counterparty,
                            "source", event.source()));
        }

        // young accounts only, so no windows build up for veterans
        if (young && plugin.getConfig().getBoolean("detection.velocity.enabled", true)) {
            long windowMinutes = Math.max(1L, plugin.getConfig().getLong("detection.velocity.window-minutes", 30L));
            double threshold = plugin.getConfig().getDouble("detection.velocity.threshold", 250_000_000.0);
            Deque<Sample> window = velocityWindows.computeIfAbsent(event.player(), k -> new ArrayDeque<>());
            // money that arrived before staff last cleared the player has been looked at
            long cleared = ledger.clearedAt(event.player());
            double total = windowSum(window, now, windowMinutes * 60L, event.amount(), cleared);
            if (threshold > 0 && total >= threshold) {
                raiseVelocity(event, total, windowMinutes, symbol);
            } else if (threshold > 0) {
                acrossServers(event.player(), null, "velocity", Math.max(now - windowMinutes * 60L, cleared + 1),
                        threshold, sum -> raiseVelocity(event, sum, windowMinutes, symbol));
            }
        }

        if (plugin.getConfig().getBoolean("detection.counterparty.enabled", true) && event.hasCounterparty()) {
            long windowMinutes = Math.max(1L, plugin.getConfig().getLong("detection.counterparty.window-minutes", 60L));
            double threshold = plugin.getConfig().getDouble("detection.counterparty.threshold", 500_000_000.0);
            String key = event.counterparty() + ">" + event.player();
            Deque<Sample> window = pairWindows.computeIfAbsent(key, k -> new ArrayDeque<>());
            // a collusion flag names both players, so clearing either one starts the pair over
            long cleared = Math.max(ledger.clearedAt(event.player()), ledger.clearedAt(event.counterparty()));
            double total = windowSum(window, now, windowMinutes * 60L, event.amount(), cleared);
            if (threshold > 0 && total >= threshold) {
                raiseCollusion(event, total, windowMinutes, symbol);
            } else if (threshold > 0) {
                acrossServers(event.player(), event.counterparty(), "collusion",
                        Math.max(now - windowMinutes * 60L, cleared + 1), threshold,
                        sum -> raiseCollusion(event, sum, windowMinutes, symbol));
            }
        }
    }

    private void raiseVelocity(MoneyEvent event, double total, long windowMinutes, String symbol) {
        String amount = Text.money(total, symbol);
        raise(event.player(), event.playerName(), "velocity",
                "New account gained " + amount + " within " + windowMinutes + "m",
                messages.get("reasons.velocity", "amount", amount, "minutes", String.valueOf(windowMinutes)));
    }

    private void raiseCollusion(MoneyEvent event, double total, long windowMinutes, String symbol) {
        String amount = Text.money(total, symbol);
        String payer = safe(event.counterpartyName());
        String receiver = safe(event.playerName());
        String detail = amount + " moved " + payer + " -> " + receiver + " within " + windowMinutes
                + "m (possible collusion)";
        String[] values = {"amount", amount, "payer", payer, "receiver", receiver,
                "minutes", String.valueOf(windowMinutes)};
        raise(event.player(), event.playerName(), "collusion", "Received: " + detail,
                messages.get("reasons.collusion-received", values));
        raise(event.counterparty(), event.counterpartyName(), "collusion", "Sent: " + detail,
                messages.get("reasons.collusion-sent", values));
    }

    /**
     * With servers sharing the database, this server's window misses money the player received on the
     * others, so the shared ledger is totalled off the main thread and {@code over} runs back on it when
     * the total reaches the threshold. Single-server storage has nothing more to count.
     */
    private void acrossServers(UUID receiver, UUID payer, String type, long since, double threshold,
                               java.util.function.DoubleConsumer over) {
        if (!ledger.shared() || ledger.isFlaggedFast(receiver, type)) {
            return;
        }
        // one check per receiver (and payer) at a time; a payment arriving meanwhile is in the next one
        String key = type + ":" + receiver + ":" + payer;
        if (!checking.add(key)) {
            return;
        }
        try {
            checks.execute(() -> {
                try {
                    double total = ledger.receivedSince(receiver, payer, since);
                    if (total >= threshold && plugin.isEnabled()) {
                        plugin.getServer().getScheduler().runTask(plugin, () -> {
                            // staff cleared one side while the total was read: that money was reviewed
                            if (Math.max(ledger.clearedAt(receiver), ledger.clearedAt(payer)) < since) {
                                over.accept(total);
                            }
                        });
                    }
                } finally {
                    checking.remove(key);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            checking.remove(key);
        }
    }

    /** Drops windows whose samples have all aged out; pair windows would otherwise grow without bound. */
    public void sweep() {
        long now = clock.instant().getEpochSecond();
        long velocitySeconds = Math.max(1L, plugin.getConfig().getLong("detection.velocity.window-minutes", 30L)) * 60L;
        long pairSeconds = Math.max(1L, plugin.getConfig().getLong("detection.counterparty.window-minutes", 60L)) * 60L;
        pruneStale(velocityWindows, now, velocitySeconds);
        pruneStale(pairWindows, now, pairSeconds);
    }

    /**
     * Whether the account counts as young under {@code young-account.max-age-days} and
     * {@code max-playtime-hours}, the rule the checks use. Never reads the disk: an online player is read
     * directly and an offline one from the ages cached at quit or by an earlier load. An offline player
     * whose age is not cached is not known to be young, so this answers false (the checks don't guess
     * either); called on the main thread, it also starts loading that age off-thread for the next call.
     */
    public boolean isYoung(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        AccountAge age = knownAge(uuid);
        if (age == null) {
            if (Bukkit.isPrimaryThread()) {
                whenAgeLoaded(uuid, () -> { });
            }
            return false;
        }
        return isYoung(age);
    }

    /** Remembers a leaving player's age so later payments to them while offline need no disk read. */
    public void rememberAge(Player player) {
        offlineAges.put(player.getUniqueId(), ageOf(player));
    }

    private static AccountAge ageOf(OfflinePlayer player) {
        long firstPlayed = player.getFirstPlayed();
        return new AccountAge(firstPlayed, firstPlayed > 0L ? player.getStatistic(Statistic.PLAY_ONE_MINUTE) : 0L);
    }

    // Main thread only, like the waiting map: the async read hands its result back with runTask.
    private void whenAgeLoaded(UUID uuid, Runnable then) {
        List<Runnable> queue = waitingForAge.get(uuid);
        if (queue != null) {
            if (queue.size() < MAX_WAITING_PER_PLAYER) {
                queue.add(then);
            }
            return;
        }
        queue = new ArrayList<>();
        queue.add(then);
        waitingForAge.put(uuid, queue);
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                AccountAge age;
                try {
                    age = ageOf(Bukkit.getOfflinePlayer(uuid));
                } catch (RuntimeException failed) {
                    age = new AccountAge(0L, 0L); // unreadable: treated as brand new, as before
                }
                AccountAge loaded = age;
                try {
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        offlineAges.put(uuid, loaded);
                        List<Runnable> waiting = waitingForAge.remove(uuid);
                        if (waiting != null) {
                            for (Runnable check : waiting) {
                                try {
                                    check.run();
                                } catch (RuntimeException failed) {
                                    plugin.getLogger().warning("EconGuard failed to analyse a money event for "
                                            + uuid + ": " + failed.getMessage());
                                }
                            }
                        }
                    });
                } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                    // shutting down
                }
            });
        } catch (IllegalPluginAccessException | IllegalStateException disabled) {
            waitingForAge.remove(uuid);
        }
    }

    private static <K> void pruneStale(Map<K, Deque<Sample>> windows, long now, long windowSeconds) {
        long cutoff = now - windowSeconds;
        windows.entrySet().removeIf(entry -> {
            Deque<Sample> deque = entry.getValue();
            while (!deque.isEmpty() && deque.peekFirst().time() < cutoff) {
                deque.removeFirst();
            }
            return deque.isEmpty();
        });
    }

    // storedReason is kept with the flag as data, in a fixed wording; shownReason is the configured alert text
    private void raise(UUID uuid, String name, String type, String storedReason, String shownReason) {
        // Dedup on the flag cache (loaded from the database, cleared with the flag), so clearing a flag
        // re-arms detection. The pending key only covers the gap until the async save lands.
        String key = uuid + ":" + type;
        if (ledger.isFlaggedFast(uuid, type) || !pendingFlags.add(key)) {
            return;
        }
        String safeName = safe(name);
        long now = clock.instant().getEpochSecond();
        long clearedBefore = ledger.clearedAt(uuid);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                // cleared while this save waited: the flag was raised from money staff have now reviewed
                if (ledger.clearedAt(uuid) != clearedBefore) {
                    return;
                }
                // a flag another server sharing the database already raised was announced there
                if (ledger.saveFlag(new Flag(uuid, safeName, type, storedReason, now)) == Ledger.FlagSave.CREATED) {
                    plugin.getServer().getScheduler().runTask(plugin, () -> alerter.alert(
                            messages.get("alerts.flagged", "player", safeName, "reason", shownReason)));
                }
            } finally {
                pendingFlags.remove(key);
            }
        });
    }

    private AccountAge knownAge(UUID uuid) {
        Player online = Bukkit.getPlayer(uuid);
        return online != null ? ageOf(online) : offlineAges.get(uuid);
    }

    private boolean isYoung(AccountAge age) {
        long maxAgeDays = Math.max(0L, plugin.getConfig().getLong("young-account.max-age-days", 3L));
        long maxPlaytimeHours = Math.max(0L, plugin.getConfig().getLong("young-account.max-playtime-hours", 10L));
        if (age == null || age.firstPlayed() <= 0L) {
            return true; // never seen before / unknown -> treat as brand new
        }
        if ((clock.millis() - age.firstPlayed()) / 86_400_000L < maxAgeDays) {
            return true;
        }
        return age.playtimeTicks() / 20L / 3600L < maxPlaytimeHours;
    }

    // clearedAt: samples at or before it were reviewed by staff and no longer count; the new sample always does
    private static double windowSum(Deque<Sample> window, long now, long windowSeconds, double newAmount,
                                    long clearedAt) {
        long cutoff = Math.max(now - windowSeconds, clearedAt + 1);
        while (!window.isEmpty() && window.peekFirst().time() < cutoff) {
            window.removeFirst();
        }
        window.addLast(new Sample(now, newAmount));
        double sum = 0.0;
        for (Sample sample : window) {
            sum += sample.amount();
        }
        return sum;
    }

    private static String safe(String name) {
        return name == null ? "Unknown" : name;
    }
}
