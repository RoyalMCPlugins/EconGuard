package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.EconGuardAPI;
import com.mystipixel.econguard.api.EconGuardFlagEvent;
import com.mystipixel.econguard.api.Flag;
import com.mystipixel.econguard.api.ItemTransfer;
import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.api.Trade;
import com.mystipixel.econguard.data.CountedNote;
import com.mystipixel.econguard.data.ItemNote;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.econguard.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.UUID;

public final class EconGuardService implements EconGuardAPI {
    static final String ITEM_ACTION = "items";

    private final JavaPlugin plugin;
    private final Ledger ledger;
    private final AbuseMonitor monitor;
    private final com.mystipixel.econguard.data.LinkedAccounts linked;
    private final ItemValuer prices;

    public EconGuardService(JavaPlugin plugin, Ledger ledger, AbuseMonitor monitor) {
        this(plugin, ledger, monitor, new com.mystipixel.econguard.data.LinkedAccounts(
                plugin, ledger, java.time.Clock.systemUTC()), null);
    }

    /** @param prices what puts a value on traded items, or null to record them without one */
    public EconGuardService(JavaPlugin plugin, Ledger ledger, AbuseMonitor monitor,
                            com.mystipixel.econguard.data.LinkedAccounts linked, ItemValuer prices) {
        this.plugin = plugin;
        this.ledger = ledger;
        this.monitor = monitor;
        this.linked = linked;
        this.prices = prices;
    }

    @Override
    public void record(MoneyEvent event) {
        if (event == null || event.player() == null) {
            return;
        }
        // Auditing must never throw back into a caller's committed money transaction.
        try {
            // the ledger queue is thread-safe, so the row is kept even if the bounce below cannot run
            // (an async caller during shutdown)
            ledger.record(monitor.isNoGain(event) ? counted(event, 0) : event);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record a money event for "
                    + event.player() + ": " + throwable.getMessage());
            return;
        }
        // analysis reads Bukkit player state, so it is main-thread only
        if (!Bukkit.isPrimaryThread()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    analyze(event);
                    received(event);
                });
            } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                // shutting down: the row is saved, only the analysis is skipped
            }
            return;
        }
        analyze(event);
        received(event);
        if (event.incoming() && !monitor.isNoGain(event)) {
            dealt(event.player(), event.playerName(), event.counterparty(), event.counterpartyName());
        }
    }

    private void dealt(UUID a, String aName, UUID b, String bName) {
        try {
            monitor.dealt(a, aName, b, bName);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard failed to check what " + a + " and " + b + " exchanged: "
                    + throwable.getMessage());
        }
    }

    private void received(MoneyEvent event) {
        if (event.incoming() && event.amount() > 0) {
            received(event.player(), event.playerName(), event.profile(), event.counterparty(),
                    event.counterpartyName(), event.counterpartyProfile(), event.source(), money(event.amount()),
                    "money" + (int) Math.floor(Math.log10(Math.max(1, event.amount()))));
        }
    }

    // what: as it goes into the alert, so a caller's own words must be literal by now
    private void received(UUID player, String name, String profile, UUID giver, String giverName, String giverProfile,
                          String source, String what, String kind) {
        if (profile == null) {
            return;
        }
        if (!Bukkit.isPrimaryThread()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> received(player, name, profile, giver, giverName,
                        giverProfile, source, what, kind));
            } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                // shutting down
            }
            return;
        }
        try {
            monitor.received(new PatternChecks.Received(player, name, profile, giver, giverName, giverProfile, source,
                    what, kind));
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard failed to check what " + player + " received: "
                    + throwable.getMessage());
        }
    }

    private String money(double amount) {
        return Text.money(amount, plugin.getConfig().getString("currency-symbol", "$"));
    }

    // long lists are in the history
    private static String shortText(String items) {
        return Text.literal(items.length() > 100 ? items.substring(0, 100) + "..." : items);
    }

    @Override
    public void record(ItemTransfer transfer) {
        if (transfer == null || !transfer.valid()) {
            return;
        }
        // Same promise as money: reporting never throws back into the caller's finished trade.
        try {
            // item data and prices are read on the main thread; off it the transfer is kept without a value
            ItemWorth worth = valuing() && Bukkit.isPrimaryThread() ? prices.worth(transfer.items()) : null;
            // one direction only says nothing about what came back, so nothing is counted
            writeItems(transfer, worth, 0);
            received(transfer);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record an item transfer from "
                    + transfer.from() + ": " + throwable.getMessage());
        }
    }

    private void received(ItemTransfer transfer) {
        received(transfer.to(), transfer.toName(), transfer.toProfile(), transfer.from(), transfer.fromName(),
                transfer.fromProfile(), transfer.source(), shortText(transfer.describe()),
                "items" + Integer.toHexString(transfer.describe().hashCode()));
    }

    @Override
    public void record(Trade trade) {
        if (trade == null || !trade.valid()) {
            return;
        }
        try {
            recordTrade(trade);
            if (Bukkit.isPrimaryThread()) {
                dealt(trade.first(), trade.firstName(), trade.second(), trade.secondName());
            }
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record a trade between " + trade.first() + " and "
                    + trade.second() + ": " + throwable.getMessage());
        }
    }

    @Override
    public void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                               double paid, List<org.bukkit.inventory.ItemStack> items, String text) {
        recordPurchase(buyer, buyerName, seller, sellerName, source, paid, items, text, null, null);
    }

    @Override
    public void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                               double paid, List<org.bukkit.inventory.ItemStack> items, String text,
                               String buyerProfile, String sellerProfile) {
        if (buyer == null || seller == null || !(paid >= 0) || Double.isInfinite(paid)) {
            return;
        }
        try {
            if (!Bukkit.isPrimaryThread()) {
                Bukkit.getScheduler().runTask(plugin, () -> recordPurchase(buyer, buyerName, seller, sellerName,
                        source, paid, items, text, buyerProfile, sellerProfile));
                return;
            }
            ItemTransfer bought = ItemTransfer.of(seller, sellerName, buyer, buyerName, source, items)
                    .description(text).profiles(sellerProfile, buyerProfile);
            if (!bought.valid()) {
                return;
            }
            received(bought);
            // without a value the payment row already names the item, so there is nothing to add
            if (!weighingSales()) {
                return;
            }
            ItemWorth worth = prices.worth(bought.items());
            if (buyer.equals(seller)) {
                writeItems(bought, worth, 0); // from one profile of theirs to another: nobody gained
                return;
            }
            boolean counting = plugin.getConfig().getBoolean("detection.item-transfers.count-as-money", true);
            double gain = TradeMath.bargain(paid, worth, saleGap());
            MoneyEvent received = writeItems(bought, worth, counting ? gain : 0);
            checkGain(received, gain, counting);
            monitor.movedPrice(buyer, buyerName, sellerName, bought.source(), gain,
                    TradeMath.bargain(paid, prices.steadyWorth(bought.items()), saleGap()));
            dealt(buyer, buyerName, seller, sellerName);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record a purchase by " + buyer + ": "
                    + throwable.getMessage());
        }
    }

    @Override
    public void recordSaleIncome(MoneyEvent income, List<org.bukkit.inventory.ItemStack> sold) {
        if (income == null || income.player() == null) {
            return;
        }
        try {
            if (!Bukkit.isPrimaryThread()) {
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> recordSaleIncome(income, sold));
                } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                    ledger.record(monitor.isNoGain(income) ? counted(income, 0) : income); // shutting down: keep the row, only the checks are skipped
                }
                return;
            }
            if (!weighingSales() || !income.incoming() || monitor.isNoGain(income)) {
                record(income);
                return;
            }
            List<org.bukkit.inventory.ItemStack> items = ItemTransfer.of(null, null, null, null, null, sold).items();
            ItemWorth worth = prices.worth(items);
            double gain = TradeMath.saleGain(income.amount(), worth, saleGap());
            recordCoins(income, gain, worth.value());
            received(income);
            monitor.movedPrice(income.player(), income.playerName(), income.counterpartyName(), income.source(), gain,
                    TradeMath.saleGain(income.amount(), prices.steadyWorth(items), saleGap()));
            dealt(income.player(), income.playerName(), income.counterparty(), income.counterpartyName());
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record a sale by " + income.player() + ": "
                    + throwable.getMessage());
        }
    }

    private boolean weighingSales() {
        return valuing() && plugin.getConfig().getBoolean("detection.item-transfers.sales", true);
    }

    private double saleGap() {
        return plugin.getConfig().getDouble("detection.item-transfers.sale-gap", 0.5);
    }

    private void recordTrade(Trade trade) {
        if (!Bukkit.isPrimaryThread()) {
            // prices and account ages are read on the main thread
            try {
                Bukkit.getScheduler().runTask(plugin, () -> record(trade));
            } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                plugin.getLogger().warning("EconGuard could not record a trade reported off the main thread "
                        + "while shutting down.");
            }
            return;
        }
        boolean valuing = valuing();
        ItemWorth firstWorth = valuing ? prices.worth(trade.firstGave()) : null;
        ItemWorth secondWorth = valuing ? prices.worth(trade.secondGave()) : null;
        for (MoneyEvent coins : coinRows(trade)) {
            // the ledger keeps the coins that moved; the checks see them less the worth of what was sold
            boolean first = coins.player().equals(trade.first());
            recordCoins(coins, valuing && coins.incoming()
                    ? TradeMath.coinGain(coins.amount(), first ? firstWorth : secondWorth, first ? secondWorth : firstWorth)
                    : coins.amount());
            received(coins);
        }
        boolean counting = valuing && plugin.getConfig().getBoolean("detection.item-transfers.count-as-money", true);
        double firstGain = valuing
                ? TradeMath.itemGain(trade.firstPaid(), trade.secondPaid(), firstWorth, secondWorth) : 0;
        double secondGain = valuing
                ? TradeMath.itemGain(trade.secondPaid(), trade.firstPaid(), secondWorth, firstWorth) : 0;

        // the first player's items reach the second, so the second player's gain rides on that row
        ItemTransfer fromFirst = ItemTransfer.of(trade.first(), trade.firstName(), trade.second(), trade.secondName(),
                trade.source(), trade.firstGave()).description(trade.firstText()).note(trade.note())
                .profiles(trade.firstProfile(), trade.secondProfile());
        ItemTransfer fromSecond = ItemTransfer.of(trade.second(), trade.secondName(), trade.first(), trade.firstName(),
                trade.source(), trade.secondGave()).description(trade.secondText()).note(trade.note())
                .profiles(trade.secondProfile(), trade.firstProfile());
        MoneyEvent toSecond = trade.firstGave().isEmpty() ? null
                : writeItems(fromFirst, firstWorth, counting ? secondGain : 0);
        MoneyEvent toFirst = trade.secondGave().isEmpty() ? null
                : writeItems(fromSecond, secondWorth, counting ? firstGain : 0);
        if (toSecond != null) {
            received(fromFirst);
        }
        if (toFirst != null) {
            received(fromSecond);
        }
        if (!valuing) {
            return;
        }
        checkGain(toSecond, secondGain, counting);
        checkGain(toFirst, firstGain, counting);
        ItemWorth firstSteady = prices.steadyWorth(trade.firstGave());
        ItemWorth secondSteady = prices.steadyWorth(trade.secondGave());
        monitor.movedPrice(trade.first(), trade.firstName(), trade.secondName(), trade.source(),
                ahead(trade.firstPaid(), trade.secondPaid(), firstWorth, secondWorth),
                ahead(trade.firstPaid(), trade.secondPaid(), firstSteady, secondSteady));
        monitor.movedPrice(trade.second(), trade.secondName(), trade.firstName(), trade.source(),
                ahead(trade.secondPaid(), trade.firstPaid(), secondWorth, firstWorth),
                ahead(trade.secondPaid(), trade.firstPaid(), secondSteady, firstSteady));
        // items nobody can price, with no items given back; what was paid for them is in the alert
        if (trade.secondGave().isEmpty()) {
            unpriced(trade.second(), trade.secondName(), trade.firstName(), firstWorth, trade.source(),
                    trade.secondPaid() - trade.firstPaid());
        }
        if (trade.firstGave().isEmpty()) {
            unpriced(trade.first(), trade.firstName(), trade.secondName(), secondWorth, trade.source(),
                    trade.firstPaid() - trade.secondPaid());
        }
        // one junk item given back stops the gain from counting, so a large one is shown to staff
        monitor.paidWithUnpriced(trade.first(), trade.firstName(), trade.secondName(), trade.source(),
                TradeMath.uncountedGain(trade.firstPaid(), trade.secondPaid(), firstWorth, secondWorth),
                firstWorth.unvalued());
        monitor.paidWithUnpriced(trade.second(), trade.secondName(), trade.firstName(), trade.source(),
                TradeMath.uncountedGain(trade.secondPaid(), trade.firstPaid(), secondWorth, firstWorth),
                secondWorth.unvalued());
    }

    // how far a player came out ahead in a trade, coins and items together
    private static double ahead(double paid, double received, ItemWorth gave, ItemWorth got) {
        return TradeMath.coinGain(received - paid, gave, got) + TradeMath.itemGain(paid, received, gave, got);
    }

    // main thread: writes the row as it is and runs the checks on the amount that counts as a gain
    private void recordCoins(MoneyEvent coins, double gain) {
        recordCoins(coins, gain, coins.amount() - gain);
    }

    // sold: what the items the coins paid for were worth, for the alert's wording
    private void recordCoins(MoneyEvent coins, double gain, double sold) {
        try {
            // the row keeps the coins that moved; the part the checks count rides in its note, so the
            // totals another server reads from a shared ledger count the same part
            ledger.record(gain == coins.amount() ? coins : counted(coins, gain));
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard could not record a money event for "
                    + coins.player() + ": " + throwable.getMessage());
            return;
        }
        if (gain == coins.amount()) {
            analyze(coins);
        } else if (gain > 0) {
            analyze(MoneyEvent.builder(coins.player(), coins.playerName()).source(coins.source())
                    .action(coins.action()).amount(gain).incoming(coins.incoming())
                    .counterparty(coins.counterparty(), coins.counterpartyName())
                    .profiles(coins.profile(), coins.counterpartyProfile()).build());
        }
        // The sale looks fair, but the items may have been the buyer's to begin with (dropped to an alt
        // and bought back), so a new account paid this much is still shown to staff.
        double alertAt = plugin.getConfig().getDouble("detection.young-incoming-transfer", 50_000_000.0);
        if (gain < coins.amount() && alertAt > 0 && coins.amount() >= alertAt && gain < alertAt) {
            try {
                monitor.youngSale(coins, Double.isFinite(sold) && sold >= 0 ? sold : coins.amount() - gain);
            } catch (Throwable throwable) {
                plugin.getLogger().warning("EconGuard failed to check a sale by " + coins.player() + ": "
                        + throwable.getMessage());
            }
        }
    }

    private static MoneyEvent counted(MoneyEvent coins, double gain) {
        return MoneyEvent.builder(coins.player(), coins.playerName()).source(coins.source()).action(coins.action())
                .amount(coins.amount()).incoming(coins.incoming())
                .counterparty(coins.counterparty(), coins.counterpartyName()).item(coins.item())
                .balanceAfter(coins.balanceAfter()).note(CountedNote.encode(gain, coins.note()))
                .profiles(coins.profile(), coins.counterpartyProfile()).build();
    }

    private boolean valuing() {
        return prices != null && plugin.getConfig().getBoolean("detection.item-transfers.enabled", true);
    }

    /** The money rows of a trade: each player's net coins, as trade plugins have always reported them. */
    static List<MoneyEvent> coinRows(Trade trade) {
        double net = trade.secondPaid() - trade.firstPaid(); // what the first player came out with
        if (net == 0) {
            return List.of();
        }
        return List.of(
                MoneyEvent.builder(trade.first(), trade.firstName()).source(trade.source()).action("trade")
                        .amount(Math.abs(net)).incoming(net > 0)
                        .counterparty(trade.second(), trade.secondName())
                        .profiles(trade.firstProfile(), trade.secondProfile()).build(),
                MoneyEvent.builder(trade.second(), trade.secondName()).source(trade.source()).action("trade")
                        .amount(Math.abs(net)).incoming(net < 0)
                        .counterparty(trade.first(), trade.firstName())
                        .profiles(trade.secondProfile(), trade.firstProfile()).build());
    }

    // writes both rows of one direction and returns the receiver's
    private MoneyEvent writeItems(ItemTransfer items, ItemWorth worth, double counted) {
        List<MoneyEvent> rows = itemRows(items, worth, counted);
        for (MoneyEvent row : rows) {
            ledger.record(row, Ledger.ITEMS);
        }
        return rows.get(1);
    }

    /**
     * The two ledger rows of items going one way: leaving the giver, then reaching the receiver. The
     * amount is the item value the checks count for the receiver, 0 on the giver's row; what the items
     * were worth goes in the note.
     */
    static List<MoneyEvent> itemRows(ItemTransfer items, ItemWorth worth, double counted) {
        String kept = worth == null ? items.note() : new ItemNote(worth.value(), worth.unvalued()).encode(items.note());
        String text = items.describe();
        MoneyEvent.Builder gave = MoneyEvent.builder(items.from(), items.fromName())
                .source(items.source()).action(ITEM_ACTION).amount(0).incoming(false)
                .counterparty(items.to(), items.toName()).item(text)
                .profiles(items.fromProfile(), items.toProfile());
        MoneyEvent.Builder got = MoneyEvent.builder(items.to(), items.toName())
                .source(items.source()).action(ITEM_ACTION).amount(counted).incoming(true)
                .counterparty(items.from(), items.fromName()).item(text)
                .profiles(items.toProfile(), items.fromProfile());
        if (kept != null) {
            gave.note(kept);
            got.note(kept);
        }
        return List.of(gave.build(), got.build());
    }

    // The receiver's row carries the gain. Counted as money, it goes through the same checks as a payment;
    // otherwise a large one is only announced.
    private void checkGain(MoneyEvent received, double gain, boolean counting) {
        if (received == null || !(gain > 0)) {
            return;
        }
        if (counting) {
            analyze(received);
            return;
        }
        double alertAt = plugin.getConfig().getDouble("detection.item-transfers.alert-value", 0.0);
        if (alertAt > 0 && gain >= alertAt) {
            monitor.itemGain(received, gain);
        }
    }

    private void unpriced(UUID receiver, String receiverName, String giverName, ItemWorth given, String source,
                          double netPaid) {
        int alertAt = plugin.getConfig().getInt("detection.item-transfers.unvalued-alert", 3);
        if (given != null && alertAt > 0 && given.unvalued() >= alertAt) {
            monitor.unpricedItems(receiver, receiverName, giverName, given.unvalued(), source, Math.max(0, netPaid));
        }
    }

    private void analyze(MoneyEvent event) {
        try {
            monitor.analyze(event);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("EconGuard failed to analyse a money event for "
                    + event.player() + ": " + throwable.getMessage());
        }
    }

    @Override
    public List<Flag> getFlags() {
        return ledger.getFlags();
    }

    @Override
    public boolean clearFlag(UUID player) {
        return clearFlag(player, null, null);
    }

    @Override
    public void clearFlags() {
        clearFlags(null, null);
    }

    @Override
    public boolean clearFlag(UUID player, String clearedBy, String note) {
        return clearFlag(player, clearedBy, note, null);
    }

    /** {@link #clearFlag(UUID, String, String)} with what staff decided, or null. */
    public boolean clearFlag(UUID player, String clearedBy, String note, String outcome) {
        List<Ledger.ClearedFlag> cleared = ledger.clear(player, clearedBy, note, outcome);
        announceCleared(cleared);
        return !cleared.isEmpty();
    }

    /** {@link #clearFlags()} that records who cleared them; the number cleared, or -1 when it failed. */
    public int clearFlags(String clearedBy, String note) {
        List<Ledger.ClearedFlag> cleared = ledger.clearAll(clearedBy, note);
        if (cleared == null) {
            return -1;
        }
        announceCleared(cleared);
        return cleared.size();
    }

    private void announceCleared(List<Ledger.ClearedFlag> cleared) {
        if (cleared.isEmpty()) {
            return;
        }
        Runnable call = () -> cleared.forEach(flag -> plugin.getServer().getPluginManager().callEvent(
                new EconGuardFlagEvent(EconGuardFlagEvent.Change.CLEARED, flag.flag(), flag.clearedBy(), flag.note())));
        if (Bukkit.isPrimaryThread()) {
            call.run();
            return;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, call);
        } catch (IllegalPluginAccessException | IllegalStateException disabled) {
            // shutting down: the clear is saved, only the event is skipped
        }
    }

    /** The database behind this service, for the staff commands. */
    public Ledger ledger() {
        return ledger;
    }

    @Override
    public List<MoneyEvent> getHistory(UUID player, int limit) {
        return ledger.recent(player, limit);
    }

    @Override
    public boolean isFlagged(UUID player) {
        return player != null && ledger.isFlaggedFast(player);
    }

    @Override
    public boolean isYoung(UUID player) {
        return monitor.isYoung(player);
    }

    public com.mystipixel.econguard.data.LinkedAccounts linked() {
        return linked;
    }

    @Override
    public java.util.concurrent.CompletableFuture<java.util.Set<UUID>> linkedAccounts(UUID player) {
        if (player == null || !linked.enabled()) {
            return java.util.concurrent.CompletableFuture.completedFuture(java.util.Set.of());
        }
        java.util.concurrent.CompletableFuture<java.util.Set<UUID>> answer = new java.util.concurrent.CompletableFuture<>();
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                java.util.Set<UUID> found = java.util.Set.of();
                try {
                    found = linked.of(player).stream().map(com.mystipixel.econguard.data.LinkedAccounts.Linked::uuid)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
                } catch (Exception exception) {
                    plugin.getLogger().warning("Could not read linked accounts: " + exception.getMessage());
                } finally {
                    answer.complete(found);
                }
            });
        } catch (IllegalPluginAccessException | IllegalStateException disabled) {
            answer.complete(java.util.Set.of());
        }
        return answer;
    }

    @Override
    public boolean allowTrade(UUID player) {
        if (!plugin.getConfig().getBoolean("enforcement.block-flagged-trades", false)) {
            return true;
        }
        return !isFlagged(player);
    }

    /** {@link #getHistory} with the time of each row. */
    public List<Ledger.Row> historyRows(UUID player, int limit) {
        return ledger.recentRows(player, limit);
    }

    /** Recent ledger rows between two specific players, either direction, newest first, with times. */
    public List<Ledger.Row> pairRecentRows(UUID a, UUID b, int limit) {
        return ledger.pairRecentRows(a, b, limit);
    }

    /** Recent ledger rows between two specific players, either direction, newest first. */
    public List<MoneyEvent> pairRecent(UUID a, UUID b, int limit) {
        return ledger.pairRecent(a, b, limit);
    }

    /** Totals received by each side of a pair from the other: {@code player -> {count, sum}}. */
    public java.util.Map<UUID, double[]> pairTotals(UUID a, UUID b) {
        return ledger.pairTotals(a, b);
    }

    public AbuseMonitor monitor() {
        return monitor;
    }

    public long ledgerCount() {
        return ledger.countLedger();
    }
}
