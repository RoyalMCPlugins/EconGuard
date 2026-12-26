package com.mystipixel.econguard.api;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Public service other plugins use to report money movements and review anti-abuse flags.
 *
 * Obtain it via {@link EconGuard#get()}. The {@code record} methods, {@link #isFlagged}, {@link #isYoung} and
 * {@link #allowTrade} never block and may be called from the main thread. {@link #getFlags},
 * {@link #clearFlag}, {@link #clearFlags} and {@link #getHistory} query the database on the calling thread:
 * call those from an async task, or use the {@code Async} variants. {@link EconGuardFlagEvent} tells when a
 * flag is raised or cleared.
 */
public interface EconGuardAPI {
    /** Record a money movement: persists it to the unified ledger and runs anti-abuse analysis. */
    void record(MoneyEvent event);

    /**
     * Record items changing hands between two players. Kept in the ledger beside money rows and shown in
     * {@code /econguard history} and {@code /econguard pair} with its estimated value. Being one direction
     * only, it is never counted by the checks: report a {@link Trade} for that. Does nothing when the
     * transfer is not {@link ItemTransfer#valid() valid}.
     */
    default void record(ItemTransfer transfer) {
    }

    /**
     * Record a finished exchange between two players: the net coins as money rows, each side's items as
     * item rows with their estimated value, and the side that came out ahead checked like an incoming
     * payment of that size. Call it from the main thread, where prices can be read. Does nothing when the
     * trade is not {@link Trade#valid() valid}.
     */
    default void record(Trade trade) {
    }

    /**
     * Record what a buyer got for their money in a sale (an auction, a player shop): the items go in the
     * ledger with their estimated value, and a buyer who paid far less than they are worth is checked as
     * if they had been paid the difference. The payment itself is reported as a {@link MoneyEvent} as
     * usual. Call it from the main thread.
     *
     * @param paid  what the buyer paid for the items
     * @param text  the reporter's wording for the items, or null to name them by type
     */
    default void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                                double paid, List<org.bukkit.inventory.ItemStack> items, String text) {
    }

    /**
     * {@link #recordPurchase(UUID, String, UUID, String, String, double, List, String)} with the RoyalSkyblock
     * profile the items went to and the one they came from, each null when unknown.
     */
    default void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                                double paid, List<org.bukkit.inventory.ItemStack> items, String text,
                                String buyerProfile, String sellerProfile) {
        recordPurchase(buyer, buyerName, seller, sellerName, source, paid, items, text);
    }

    /**
     * Record a seller's income from a sale together with the items it paid for. The row is kept as given;
     * the checks see the amount less what the items were worth, so a fair sale is no gain and a junk item
     * sold for a fortune is nearly all gain. Items with no price count for nothing. Call it from the main
     * thread.
     */
    default void recordSaleIncome(MoneyEvent income, List<org.bukkit.inventory.ItemStack> sold) {
        record(income);
    }

    /** Current anti-abuse flags awaiting review. Blocks on the database. */
    List<Flag> getFlags();

    /** Remove the flag(s) for a player. Returns true if anything was cleared. Blocks on the database. */
    boolean clearFlag(UUID player);

    /**
     * {@link #clearFlag(UUID)} that keeps who cleared it and why in the flag history. Blocks on the database.
     *
     * @param clearedBy a staff name, or null
     * @param note      or null
     */
    default boolean clearFlag(UUID player, String clearedBy, String note) {
        return clearFlag(player);
    }

    /** {@link #getFlags} off the calling thread. Completes on a background thread. */
    default CompletableFuture<List<Flag>> getFlagsAsync() {
        return CompletableFuture.supplyAsync(this::getFlags);
    }

    /** {@link #getHistory} off the calling thread. Completes on a background thread. */
    default CompletableFuture<List<MoneyEvent>> getHistoryAsync(UUID player, int limit) {
        return CompletableFuture.supplyAsync(() -> getHistory(player, limit));
    }

    /** {@link #clearFlag(UUID, String, String)} off the calling thread. Completes on a background thread. */
    default CompletableFuture<Boolean> clearFlagAsync(UUID player, String clearedBy, String note) {
        return CompletableFuture.supplyAsync(() -> clearFlag(player, clearedBy, note));
    }

    /** Clear all flags. Blocks on the database. */
    void clearFlags();

    /** Recent money movements for a player, newest first. Item transfers are not included. Blocks on the database. */
    List<MoneyEvent> getHistory(UUID player, int limit);

    /** Whether this player currently carries an anti-abuse flag. O(1); safe on the main thread. */
    boolean isFlagged(UUID player);

    /**
     * Whether this player's account is young ({@code young-account.max-age-days} /
     * {@code max-playtime-hours}), by the same rule the anti-abuse checks use. Never blocks; safe on the
     * main thread. An offline player whose age has not been read yet answers false and, when called on
     * the main thread, has it loaded in the background so a later call is exact. Always false on an
     * EconGuard that predates this method.
     */
    default boolean isYoung(UUID player) {
        return false;
    }

    /**
     * The other accounts seen on the same connection as this player lately, when the server owner turned
     * {@code linked-accounts} on. Family members and flatmates share a connection too, so treat it as a hint.
     * Completes on a background thread, and with an empty set while the option is off or when it cannot tell.
     */
    default CompletableFuture<java.util.Set<UUID>> linkedAccounts(UUID player) {
        return CompletableFuture.completedFuture(java.util.Set.of());
    }

    /**
     * The pre-trade policy check: false means this player's trades should be refused right now.
     * Returns false only when the player is flagged AND {@code enforcement.block-flagged-trades} is
     * on. With enforcement off (the default) flags stay alert-only and this always permits.
     */
    boolean allowTrade(UUID player);
}
