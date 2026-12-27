package com.mystipixel.econguard.api;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.List;
import java.util.UUID;
import java.util.Optional;

/**
 * Convenience accessor for the {@link EconGuardAPI} service.
 *
 * <p>Feature plugins that compile against EconGuard can use the typed builder:
 * <pre>{@code
 * EconGuard.get().ifPresent(api -> api.record(
 *     MoneyEvent.builder(uuid, name).source(Sources.BANK).action("deposit")
 *               .amount(amount).incoming(false).build()));
 * }</pre>
 *
 * <p>Plugins that would rather not take a build-time dependency on EconGuard can instead call the
 * flat {@link #record(UUID, String, String, String, double, boolean, double, UUID, String, String, String)}
 * bridge by reflection:
 * <pre>{@code
 * Class<?> eg = Class.forName("com.mystipixel.econguard.api.EconGuard");
 * eg.getMethod("record", UUID.class, String.class, String.class, String.class, double.class,
 *              boolean.class, double.class, UUID.class, String.class, String.class, String.class)
 *   .invoke(null, uuid, name, "bank", "deposit", amount, false, balanceAfter, null, null, null, null);
 * }</pre>
 *
 * <p>Every reporter here also exists with two more strings at the end: the id of the RoyalSkyblock profile the money
 * or items were on, and the other side's. Pass what is known and null for the rest, never a guess. They are missing
 * on an EconGuard that predates them, so look those up first and fall back to the shorter ones.
 */
public final class EconGuard {
    private EconGuard() {
    }

    public static Optional<EconGuardAPI> get() {
        RegisteredServiceProvider<EconGuardAPI> provider =
                Bukkit.getServicesManager().getRegistration(EconGuardAPI.class);
        return provider == null ? Optional.empty() : Optional.ofNullable(provider.getProvider());
    }

    /**
     * Reflection-friendly recorder (JDK types only); a no-op when the service is unavailable. Pass
     * {@link Double#NaN} for {@code balanceAfter} when there is no running balance, {@code null} for unused references.
     */
    public static void record(UUID player, String playerName, String source, String action,
                              double amount, boolean incoming, double balanceAfter,
                              UUID counterparty, String counterpartyName, String item, String note) {
        record(player, playerName, source, action, amount, incoming, balanceAfter, counterparty, counterpartyName,
                item, note, null, null);
    }

    /** The same, with the profile the money was on and the other side's, each null when unknown. */
    public static void record(UUID player, String playerName, String source, String action,
                              double amount, boolean incoming, double balanceAfter,
                              UUID counterparty, String counterpartyName, String item, String note,
                              String profile, String counterpartyProfile) {
        get().ifPresent(api -> {
            MoneyEvent.Builder builder = MoneyEvent.builder(player, playerName)
                    .source(source == null ? Sources.OTHER : source)
                    .action(action == null ? "transaction" : action)
                    .amount(amount)
                    .incoming(incoming)
                    .balanceAfter(balanceAfter)
                    .profiles(profile, counterpartyProfile);
            if (counterparty != null) {
                builder.counterparty(counterparty, counterpartyName);
            }
            if (item != null) {
                builder.item(item);
            }
            if (note != null) {
                builder.note(note);
            }
            api.record(builder.build());
        });
    }

    /**
     * Reflection-friendly item transfer recorder; a no-op when the service is unavailable. {@code items} are
     * the stacks that went from one player to the other. {@code description} is the caller's wording for
     * them, or {@code null} to have them named by type. Look it up with
     * {@code getMethod("recordItems", UUID.class, String.class, UUID.class, String.class, String.class,
     * List.class, String.class, String.class)}; it is missing on an EconGuard older than item transfers.
     */
    public static void recordItems(UUID from, String fromName, UUID to, String toName, String source,
                                   List<ItemStack> items, String description, String note) {
        recordItems(from, fromName, to, toName, source, items, description, note, null, null);
    }

    /** The same, with the giver's and the receiver's profile, each null when unknown. */
    public static void recordItems(UUID from, String fromName, UUID to, String toName, String source,
                                   List<ItemStack> items, String description, String note,
                                   String fromProfile, String toProfile) {
        get().ifPresent(api -> api.record(
                ItemTransfer.of(from, fromName, to, toName, source, items).description(description).note(note)
                        .profiles(fromProfile, toProfile)));
    }

    /**
     * Reflection-friendly trade recorder; a no-op when the service is unavailable. One call for the whole
     * exchange: the coins each player paid, the stacks each handed over and, optionally, the caller's
     * wording for them. Look it up with {@code getMethod("recordTrade", UUID.class, String.class,
     * UUID.class, String.class, String.class, double.class, double.class, List.class, String.class,
     * List.class, String.class, String.class)}; it is missing on an EconGuard that does not value items.
     */
    public static void recordTrade(UUID first, String firstName, UUID second, String secondName, String source,
                                   double firstPaid, double secondPaid,
                                   List<ItemStack> firstGave, String firstText,
                                   List<ItemStack> secondGave, String secondText, String note) {
        recordTrade(first, firstName, second, secondName, source, firstPaid, secondPaid, firstGave, firstText,
                secondGave, secondText, note, null, null);
    }

    /** The same, with each player's profile, null when unknown. */
    public static void recordTrade(UUID first, String firstName, UUID second, String secondName, String source,
                                   double firstPaid, double secondPaid,
                                   List<ItemStack> firstGave, String firstText,
                                   List<ItemStack> secondGave, String secondText, String note,
                                   String firstProfile, String secondProfile) {
        get().ifPresent(api -> api.record(
                Trade.between(first, firstName, second, secondName, source)
                        .coins(firstPaid, secondPaid)
                        .items(firstGave, secondGave)
                        .describedAs(firstText, secondText)
                        .note(note)
                        .profiles(firstProfile, secondProfile)));
    }

    /**
     * Reflection-friendly {@link EconGuardAPI#recordPurchase}: what a buyer got for {@code paid} in a sale.
     * Look it up with {@code getMethod("recordPurchase", UUID.class, String.class, UUID.class, String.class,
     * String.class, double.class, List.class, String.class)}; missing on an EconGuard that does not weigh sales.
     */
    public static void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                                      double paid, List<ItemStack> items, String text) {
        recordPurchase(buyer, buyerName, seller, sellerName, source, paid, items, text, null, null);
    }

    /** The same, with the buyer's and the seller's profile, each null when unknown. */
    public static void recordPurchase(UUID buyer, String buyerName, UUID seller, String sellerName, String source,
                                      double paid, List<ItemStack> items, String text,
                                      String buyerProfile, String sellerProfile) {
        get().ifPresent(api -> api.recordPurchase(buyer, buyerName, seller, sellerName, source, paid, items, text,
                buyerProfile, sellerProfile));
    }

    /**
     * Reflection-friendly {@link EconGuardAPI#recordSaleIncome}: a seller's income and the items it paid
     * for. Look it up with {@code getMethod("recordSaleIncome", UUID.class, String.class, String.class,
     * String.class, double.class, UUID.class, String.class, String.class, List.class)}.
     */
    public static void recordSaleIncome(UUID seller, String sellerName, String source, String action, double amount,
                                        UUID buyer, String buyerName, String item, List<ItemStack> sold) {
        recordSaleIncome(seller, sellerName, source, action, amount, buyer, buyerName, item, sold, null, null);
    }

    /** The same, with the seller's and the buyer's profile, each null when unknown. */
    public static void recordSaleIncome(UUID seller, String sellerName, String source, String action, double amount,
                                        UUID buyer, String buyerName, String item, List<ItemStack> sold,
                                        String sellerProfile, String buyerProfile) {
        get().ifPresent(api -> {
            MoneyEvent.Builder builder = MoneyEvent.builder(seller, sellerName)
                    .source(source == null ? Sources.OTHER : source)
                    .action(action == null ? "sale" : action)
                    .amount(amount)
                    .incoming(true)
                    .profiles(sellerProfile, buyerProfile);
            if (buyer != null) {
                builder.counterparty(buyer, buyerName);
            }
            if (item != null) {
                builder.item(item);
            }
            api.recordSaleIncome(builder.build(), sold);
        });
    }

    /**
     * Reflection-friendly {@link EconGuardAPI#isYoung}: whether the account is young by EconGuard's
     * young-account rule. False when the service is unavailable. Never blocks. Look it up with
     * {@code getMethod("isYoung", UUID.class)}; missing on an EconGuard that predates it.
     */
    public static boolean isYoung(UUID player) {
        return get().map(api -> api.isYoung(player)).orElse(false);
    }

    /**
     * Reflection-friendly {@link EconGuardAPI#isFlagged}: whether the player carries an anti-abuse flag.
     * False when the service is unavailable. O(1), safe on the main thread. Look it up with
     * {@code getMethod("isFlagged", UUID.class)}.
     */
    public static boolean isFlagged(UUID player) {
        return player != null && get().map(api -> api.isFlagged(player)).orElse(false);
    }

    /**
     * Reflection-friendly {@link EconGuardAPI#linkedAccounts}: other accounts seen on the same connection.
     * An empty set when the service is unavailable or the option is off. Never blocks. Look it up with
     * {@code getMethod("linkedAccounts", UUID.class)}; missing on an EconGuard that predates it.
     */
    public static java.util.concurrent.CompletableFuture<java.util.Set<UUID>> linkedAccounts(UUID player) {
        return get().map(api -> api.linkedAccounts(player))
                .orElseGet(() -> java.util.concurrent.CompletableFuture.completedFuture(java.util.Set.of()));
    }

    /**
     * Reflection-friendly pre-trade veto: false means refuse this player's trades (flagged and
     * {@code enforcement.block-flagged-trades} on). True when the service is unavailable. O(1), safe on every trade.
     */
    public static boolean allowTrade(UUID player) {
        return get().map(api -> api.allowTrade(player)).orElse(true);
    }
}
