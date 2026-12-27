package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.EconGuardFlagEvent;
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

    // what the shared database knows of an account's time on every server, and when it was read
    private record NetworkAge(long firstPlayed, long playSeconds, long loadedAt) {
    }

    private record LargeAlert(long time, double amount, boolean incoming) {
    }

    private static final int AGE_CACHE_SIZE = 10_000;
    // how long the network-wide age of an account that is still young is trusted before it is read again
    private static final long NETWORK_AGE_SECONDS = 600;
    private static final long NETWORK_AGE_RETRY_SECONDS = 60;
    // the two sides of one transfer are reported together; this only has to outlast a slow reporter
    private static final long SAME_TRANSFER_SECONDS = 10;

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
    // Accounts on servers sharing the database only: a player new here may have played for months next door.
    private final Map<UUID, NetworkAge> networkAges = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, NetworkAge> eldest) {
                    return size() > AGE_CACHE_SIZE;
                }
            });
    // when each online player joined this server, in epoch seconds; shared databases only
    private final Map<UUID, Long> sessions = new ConcurrentHashMap<>();
    // "payer>receiver:source" of large transfers announced for one side only; main thread only
    private final Map<String, LargeAlert> largeAlerts = new java.util.HashMap<>();
    // when each player's last large-transaction alert went out, with a cooldown set; main thread only
    private final Map<UUID, Long> lastLargeAlert = new java.util.HashMap<>();
    // payees whose age is being read, with the checks that wait for it; main thread only
    private final Map<UUID, List<Runnable>> waitingForAge = new java.util.HashMap<>();
    private static final int MAX_WAITING_PER_PLAYER = 256;

    private final Clock clock;

    // Cross-server window checks: a few threads and a bounded queue, so a burst of payments can't start a
    // thread or a query each. A check dropped when the queue is full runs again with the next payment.
    private final java.util.concurrent.Executor checks;
    private final PatternChecks patterns;
    private final SkyblockProfiles profiles;
    private final Set<String> checking = ConcurrentHashMap.newKeySet();

    public AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages,
                        SkyblockProfiles profiles) {
        this(plugin, ledger, alerter, messages, profiles, Clock.systemUTC(), checkPool());
    }

    // tests: checks run inline
    AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages,
                 SkyblockProfiles profiles, Clock clock) {
        this(plugin, ledger, alerter, messages, profiles, clock, Runnable::run);
    }

    AbuseMonitor(JavaPlugin plugin, Ledger ledger, Alerter alerter, MessageManager messages,
                 SkyblockProfiles profiles, Clock clock, java.util.concurrent.Executor checks) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.alerter = alerter;
        this.messages = messages;
        this.profiles = profiles;
        this.clock = clock;
        this.checks = checks;
        this.patterns = new PatternChecks(plugin, ledger, alerter, messages, profiles, clock, checks,
                (player, then) -> withAge(player, () -> {
                    AccountAge age = knownAge(player);
                    then.accept(age != null && isYoung(age));
                }));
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

    /** Money that reached the player without making them richer: their own, or their coop's. Any thread. */
    boolean isNoGain(MoneyEvent event) {
        return event.incoming() && (profiles.isOwnMoney(event) || profiles.isCoopShare(event));
    }

    /** Money or items reached a player from somebody else, or from another profile of their own. Main thread. */
    void received(PatternChecks.Received received) {
        patterns.received(received);
    }

    public void analyze(MoneyEvent event) {
        if (profiles.isOwnMoney(event)) {
            return;
        }
        long now = clock.instant().getEpochSecond();
        String symbol = plugin.getConfig().getString("currency-symbol", "$");

        double largeThreshold = largeThreshold(event.source());
        if (largeThreshold > 0 && event.amount() >= largeThreshold && !otherSideAnnounced(event, now)
                && !coolingDown(event.player(), now)) {
            rememberSide(event, now);
            String party = event.hasCounterparty()
                    ? messages.get("alerts.large-transaction-party", "counterparty", shown(event.counterpartyName())) : "";
            alerter.alert(messages.get("alerts.large-transaction", "player", shown(event.playerName()),
                    "action", Text.literal(event.action()), "amount", Text.money(event.amount(), symbol),
                    "source", Text.literal(event.source()), "party", party));
        }

        if (!event.incoming() || isRefund(event)) {
            return;
        }
        if (isNoGain(event)) {
            patterns.coopShare(event);
            return;
        }
        // Guessing "young" for an age that is not known yet flagged veterans whose auction sold while they
        // were away, so the checks wait until it has been read.
        patterns.paid(event);
        withAge(event.player(), () -> incomingChecks(event, now, symbol, isYoung(knownAge(event.player()))));
    }

    // a source's own threshold when the config names one, so a busy bazaar can sit higher than /pay
    private double largeThreshold(String source) {
        var sources = plugin.getConfig().getConfigurationSection("detection.large-transaction-sources");
        if (sources != null && source != null) {
            for (String key : sources.getKeys(false)) {
                if (key.equalsIgnoreCase(source)) {
                    return sources.getDouble(key);
                }
            }
        }
        return plugin.getConfig().getDouble("detection.large-transaction", 100_000_000.0);
    }

    private boolean coolingDown(UUID player, long now) {
        long seconds = plugin.getConfig().getLong("detection.large-transaction-cooldown-seconds", 0L);
        if (seconds <= 0) {
            return false;
        }
        Long last = lastLargeAlert.get(player);
        if (last != null && now - last < seconds) {
            return true;
        }
        lastLargeAlert.put(player, now);
        return false;
    }

    // Both players of a large payment are reported, and one alert naming both is enough. What the receiver
    // counts is never more than the payer paid (a sale fee, or the worth of what was sold, comes off).
    private boolean otherSideAnnounced(MoneyEvent event, long now) {
        if (!event.hasCounterparty()) {
            return false;
        }
        String key = transferKey(event);
        LargeAlert other = largeAlerts.get(key);
        if (other != null && other.incoming() != event.incoming() && now - other.time() <= SAME_TRANSFER_SECONDS
                && (event.incoming() ? event.amount() <= other.amount() : event.amount() >= other.amount())) {
            largeAlerts.remove(key);
            return true;
        }
        return false;
    }

    private void rememberSide(MoneyEvent event, long now) {
        if (event.hasCounterparty()) {
            largeAlerts.put(transferKey(event), new LargeAlert(now, event.amount(), event.incoming()));
        }
    }

    private static String transferKey(MoneyEvent event) {
        return (event.incoming() ? event.counterparty() + ">" + event.player()
                : event.player() + ">" + event.counterparty()) + ":" + event.source();
    }

    // A player's own money coming back (an outbid auction): nobody paid them, so it is no gain.
    static boolean isRefund(MoneyEvent event) {
        return event.incoming() && !event.hasCounterparty() && event.action() != null
                && event.action().toLowerCase(java.util.Locale.ROOT).endsWith("refund");
    }

    /** Two players finished a trade or a sale with each other. Call once its rows are recorded. */
    public void dealt(UUID a, String aName, UUID b, String bName) {
        patterns.dealt(a, aName, b, bName);
    }

    /** Announces a large gain in item value where item value is kept out of the money checks. */
    public void itemGain(MoneyEvent received, double gain) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        alerter.alert(messages.get("alerts.item-gain", "player", shown(received.playerName()),
                "amount", Text.money(gain, symbol), "counterparty", shown(received.counterpartyName()),
                "source", Text.literal(received.source())));
    }

    /**
     * A young account paid a large sum for items worth about as much. Not flagged, since the sale is fair
     * on its face, but announced: the items may have come from the buyer in the first place.
     */
    public void youngSale(MoneyEvent coins, double itemsWorth) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        withAge(coins.player(), () -> {
            if (isYoung(knownAge(coins.player()))) {
                alerter.alert(messages.get("alerts.young-sale", "player", shown(coins.playerName()),
                        "amount", Text.money(coins.amount(), symbol), "worth", Text.money(itemsWorth, symbol),
                        "counterparty", shown(coins.counterpartyName()), "source", Text.literal(coins.source())));
            }
        });
    }

    /**
     * A young account handed several items nobody can price, giving no items back: announced for staff
     * to look at with what it paid, never flagged, since no value is known.
     */
    public void unpricedItems(UUID receiver, String receiverName, String giverName, int stacks, String source,
                              double paid) {
        String symbol = plugin.getConfig().getString("currency-symbol", "$");
        withAge(receiver, () -> {
            if (isYoung(knownAge(receiver))) {
                alerter.alert(messages.get("alerts.unpriced-items", "player", shown(receiverName),
                        "count", String.valueOf(stacks), "counterparty", shown(giverName),
                        "source", Text.literal(source),
                        "paid", Text.money(paid, symbol)));
            }
        });
    }

    /**
     * A player who came out {@code gain} ahead of the priced part of a trade, in which they also gave
     * items nobody can price. Those items may well be worth the difference, so it is never flagged, but one
     * worthless item must not hide a large transfer: announced from {@code detection.large-transaction}
     * for everyone and from {@code detection.young-incoming-transfer} for a young account.
     */
    public void paidWithUnpriced(UUID receiver, String receiverName, String giverName, String source, double gain,
                                 int unpricedStacks) {
        if (!(gain > 0)) {
            return;
        }
        double large = largeThreshold(source);
        double youngLimit = plugin.getConfig().getDouble("detection.young-incoming-transfer", 50_000_000.0);
        Runnable alert = () -> alerter.alert(messages.get("alerts.unpriced-payment", "player", shown(receiverName),
                "amount", Text.money(gain, plugin.getConfig().getString("currency-symbol", "$")),
                "count", String.valueOf(unpricedStacks), "counterparty", shown(giverName),
                "source", Text.literal(source)));
        if (large > 0 && gain >= large) {
            alert.run();
        } else if (youngLimit > 0 && gain >= youngLimit) {
            withAge(receiver, () -> {
                if (isYoung(knownAge(receiver))) {
                    alert.run();
                }
            });
        }
    }

    /**
     * A deal in which a player came out {@code gain} ahead by today's market price, and {@code steadyGain}
     * by a price near the item's base. When only the second one is large, the market may have been moved to
     * make the deal look fair: announced, never flagged, since prices also move by themselves.
     */
    public void movedPrice(UUID receiver, String receiverName, String giverName, String source, double gain,
                           double steadyGain) {
        double large = largeThreshold(source);
        if (large > 0 && steadyGain >= large && gain < large) {
            alerter.alert(messages.get("alerts.moved-price", "player", shown(receiverName),
                    "amount", Text.money(steadyGain, plugin.getConfig().getString("currency-symbol", "$")),
                    "counterparty", shown(giverName), "source", Text.literal(source)));
        }
    }

    private void incomingChecks(MoneyEvent event, long now, String symbol, boolean young) {

        double youngIncoming = plugin.getConfig().getDouble("detection.young-incoming-transfer", 50_000_000.0);
        if (young && event.hasCounterparty() && youngIncoming > 0 && event.amount() >= youngIncoming) {
            String amount = Text.money(event.amount(), symbol);
            String counterparty = safe(event.counterpartyName());
            raise(event.player(), event.playerName(), "young-incoming",
                    "New account received " + amount + " from " + counterparty + " via " + event.source(),
                    messages.get("reasons.young-incoming", "amount", amount, "counterparty", Text.literal(counterparty),
                            "source", Text.literal(event.source())));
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
        String[] values = {"amount", amount, "payer", Text.literal(payer), "receiver", Text.literal(receiver),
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
        patterns.sweep();
        long cooldown = plugin.getConfig().getLong("detection.large-transaction-cooldown-seconds", 0L);
        lastLargeAlert.values().removeIf(last -> now - last >= cooldown);
        largeAlerts.values().removeIf(alert -> now - alert.time() > SAME_TRANSFER_SECONDS);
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
        if (!settled(uuid, age) && Bukkit.isPrimaryThread()) {
            whenAgeLoaded(uuid, () -> { });
        }
        if (age == null) {
            // what this server alone knows, until the other servers' part has been read
            age = localAge(uuid);
        }
        return age != null && isYoung(age);
    }

    /**
     * A player joined: on a shared database, notes this server's view of the account there and reads what
     * the other servers know, so the first payment does not have to wait for it.
     */
    public void joined(Player player) {
        if (!ledger.shared()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        sessions.put(uuid, clock.instant().getEpochSecond());
        AccountAge local = ageOf(player);
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin,
                    () -> remember(uuid, ledger.saveAccount(uuid, local.firstPlayed(), local.playtimeTicks() / 20L, 0L)));
        } catch (IllegalPluginAccessException | IllegalStateException disabled) {
            // shutting down
        }
    }

    /** A player left: remembers their age so later payments to them while offline need no disk read. */
    public void left(Player player) {
        UUID uuid = player.getUniqueId();
        AccountAge local = ageOf(player);
        offlineAges.put(uuid, local);
        if (!ledger.shared()) {
            return;
        }
        long played = endSession(uuid);
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> remember(uuid,
                    ledger.saveAccount(uuid, local.firstPlayed(), local.playtimeTicks() / 20L, played)));
        } catch (IllegalPluginAccessException | IllegalStateException disabled) {
            // shutting down: savePlaying has the players who were online
        }
    }

    /** Saves the playing time of everyone still online. Call on disable, on the main thread. */
    public void savePlaying() {
        if (!ledger.shared() || ledger.away()) {
            return; // with the database away each write would hold the shutdown for a connection timeout
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            AccountAge local = ageOf(player);
            if (ledger.saveAccount(player.getUniqueId(), local.firstPlayed(), local.playtimeTicks() / 20L,
                    endSession(player.getUniqueId())) == null) {
                return;
            }
        }
    }

    private long endSession(UUID uuid) {
        Long since = sessions.remove(uuid);
        return since == null ? 0L : Math.max(0L, clock.instant().getEpochSecond() - since);
    }

    private void remember(UUID uuid, Ledger.Account account) {
        long now = clock.instant().getEpochSecond();
        if (account != null) {
            networkAges.put(uuid, new NetworkAge(account.firstPlayed(), account.playSeconds(), now));
            return;
        }
        // unreadable: keep what was known, or go by what this server knows, and look again soon
        long retry = now - NETWORK_AGE_SECONDS + NETWORK_AGE_RETRY_SECONDS;
        networkAges.compute(uuid, (id, known) -> known == null ? new NetworkAge(0L, 0L, retry)
                : new NetworkAge(known.firstPlayed(), known.playSeconds(), retry));
    }

    // Runs now when the age is known well enough to judge, otherwise once it has been read.
    private void withAge(UUID uuid, Runnable check) {
        if (settled(uuid, knownAge(uuid))) {
            check.run();
        } else {
            whenAgeLoaded(uuid, check);
        }
    }

    // An account past the young limits stays past them, so only a young one's network age goes stale.
    private boolean settled(UUID uuid, AccountAge age) {
        if (age == null) {
            return false;
        }
        if (!ledger.shared() || !isYoung(age)) {
            return true;
        }
        NetworkAge network = networkAges.get(uuid);
        return network != null && clock.instant().getEpochSecond() - network.loadedAt() < NETWORK_AGE_SECONDS;
    }

    private static AccountAge ageOf(OfflinePlayer player) {
        long firstPlayed = player.getFirstPlayed();
        return new AccountAge(firstPlayed, firstPlayed > 0L ? player.getStatistic(Statistic.PLAY_ONE_MINUTE) : 0L);
    }

    // Main thread only, like the waiting map and the queued checks: the async read hands its result back with runTask.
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
        boolean readLocal = localAge(uuid) == null;
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                AccountAge age = null;
                if (readLocal) {
                    try {
                        age = ageOf(Bukkit.getOfflinePlayer(uuid));
                    } catch (RuntimeException failed) {
                        age = new AccountAge(0L, 0L); // unreadable: treated as brand new, as before
                    }
                }
                if (ledger.shared()) {
                    remember(uuid, ledger.account(uuid));
                }
                AccountAge loaded = age;
                try {
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (loaded != null) {
                            offlineAges.put(uuid, loaded);
                        }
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
        String storedName = safe(name);
        long now = clock.instant().getEpochSecond();
        long clearedBefore = ledger.clearedAt(uuid);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                // cleared while this save waited: the flag was raised from money staff have now reviewed
                if (ledger.clearedAt(uuid) != clearedBefore) {
                    return;
                }
                // a flag another server sharing the database already raised was announced there
                Flag flag = new Flag(uuid, storedName, type, storedReason, now);
                if (ledger.saveFlag(flag, clearedBefore) == Ledger.FlagSave.CREATED) {
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        alerter.flagged(messages.get("alerts.flagged", "player", shown(name), "reason", shownReason));
                        plugin.getServer().getPluginManager().callEvent(new EconGuardFlagEvent(
                                EconGuardFlagEvent.Change.RAISED, flag, null, null));
                    });
                }
            } finally {
                pendingFlags.remove(key);
            }
        });
    }

    // The account's age as far as it is known, across every server sharing the database; null while a part
    // that could change the answer has not been read.
    private AccountAge knownAge(UUID uuid) {
        AccountAge local = localAge(uuid);
        if (local == null || !ledger.shared() || !isYoung(local)) {
            return local; // time on other servers can only add to what makes this one old enough
        }
        NetworkAge network = networkAges.get(uuid);
        if (network == null) {
            return null;
        }
        long firstPlayed = local.firstPlayed() <= 0L ? network.firstPlayed()
                : network.firstPlayed() <= 0L ? local.firstPlayed()
                : Math.min(local.firstPlayed(), network.firstPlayed());
        Long session = sessions.get(uuid);
        long playing = session == null ? 0L : Math.max(0L, clock.instant().getEpochSecond() - session);
        return new AccountAge(firstPlayed,
                Math.max(local.playtimeTicks(), (network.playSeconds() + playing) * 20L));
    }

    private AccountAge localAge(UUID uuid) {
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

    // a name as it goes into a chat line: whatever colour codes it holds show as typed
    private static String shown(String name) {
        return Text.literal(safe(name));
    }
}
