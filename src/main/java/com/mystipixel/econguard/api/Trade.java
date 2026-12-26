package com.mystipixel.econguard.api;

import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * A finished exchange between two players: the coins and the items each side handed over. Report the
 * whole trade in one call and EconGuard records the net coins, both item transfers and their estimated
 * value, and checks the side that came out ahead like an incoming payment of that size.
 *
 * <pre>{@code
 * EconGuard.get().ifPresent(api -> api.record(
 *     Trade.between(a.getUniqueId(), a.getName(), b.getUniqueId(), b.getName(), Sources.TRADE)
 *          .coins(aPaid, bPaid)
 *          .items(aGave, bGave)));
 * }</pre>
 *
 * A gift is a trade with one side empty.
 *
 * @param firstText  how the first player's items read in the ledger, or null to name them by type
 * @param secondText the same for the second player's items
 * @param firstProfile  the id of the first player's RoyalSkyblock profile, or null when unknown
 * @param secondProfile the same for the second player
 */
public record Trade(UUID first, String firstName, UUID second, String secondName, String source,
                    double firstPaid, double secondPaid,
                    List<ItemStack> firstGave, String firstText,
                    List<ItemStack> secondGave, String secondText, String note,
                    String firstProfile, String secondProfile) {

    public Trade {
        firstGave = firstGave == null ? List.of() : List.copyOf(firstGave);
        secondGave = secondGave == null ? List.of() : List.copyOf(secondGave);
        source = source == null || source.isBlank() ? Sources.OTHER : source;
        firstProfile = Profiles.known(firstProfile);
        secondProfile = Profiles.known(secondProfile);
    }

    /** A trade whose profiles are not known. */
    public Trade(UUID first, String firstName, UUID second, String secondName, String source,
                 double firstPaid, double secondPaid, List<ItemStack> firstGave, String firstText,
                 List<ItemStack> secondGave, String secondText, String note) {
        this(first, firstName, second, secondName, source, firstPaid, secondPaid, firstGave, firstText,
                secondGave, secondText, note, null, null);
    }

    public static Trade between(UUID first, String firstName, UUID second, String secondName, String source) {
        return new Trade(first, firstName, second, secondName, source, 0, 0, List.of(), null, List.of(), null, null);
    }

    /** The coins each player handed over. */
    public Trade coins(double firstPaid, double secondPaid) {
        return new Trade(first, firstName, second, secondName, source, firstPaid, secondPaid,
                firstGave, firstText, secondGave, secondText, note, firstProfile, secondProfile);
    }

    /** The stacks each player handed over. Empty slots are skipped. */
    public Trade items(Collection<ItemStack> firstGave, Collection<ItemStack> secondGave) {
        return new Trade(first, firstName, second, secondName, source, firstPaid, secondPaid,
                stacks(firstGave), firstText, stacks(secondGave), secondText, note, firstProfile, secondProfile);
    }

    /** The caller's own wording for each side's items (names, enchantments, contents). */
    public Trade describedAs(String firstText, String secondText) {
        return new Trade(first, firstName, second, secondName, source, firstPaid, secondPaid,
                firstGave, firstText, secondGave, secondText, note, firstProfile, secondProfile);
    }

    public Trade note(String note) {
        return new Trade(first, firstName, second, secondName, source, firstPaid, secondPaid,
                firstGave, firstText, secondGave, secondText, note, firstProfile, secondProfile);
    }

    /** The profile each player was on, null when unknown. */
    public Trade profiles(String firstProfile, String secondProfile) {
        return new Trade(first, firstName, second, secondName, source, firstPaid, secondPaid,
                firstGave, firstText, secondGave, secondText, note, firstProfile, secondProfile);
    }

    /** Two different players, and amounts that are numbers. */
    public boolean valid() {
        return first != null && second != null && !first.equals(second)
                && Double.isFinite(firstPaid) && Double.isFinite(secondPaid) && firstPaid >= 0 && secondPaid >= 0;
    }

    private static List<ItemStack> stacks(Collection<ItemStack> items) {
        List<ItemStack> kept = new ArrayList<>();
        if (items != null) {
            for (ItemStack stack : items) {
                if (stack != null && stack.getAmount() > 0 && !stack.getType().isAir()) {
                    kept.add(stack);
                }
            }
        }
        return kept;
    }
}
