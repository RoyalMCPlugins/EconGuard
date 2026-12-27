package com.mystipixel.econguard.api;

import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * Items that changed hands between two players without (or beside) a payment, such as one side of a
 * trade. Report each direction on its own: a swap is two transfers.
 *
 * <pre>{@code
 * EconGuard.get().ifPresent(api -> api.record(
 *     ItemTransfer.of(giver.getUniqueId(), giver.getName(), taker.getUniqueId(), taker.getName(),
 *                     Sources.TRADE, stacks)));
 * }</pre>
 *
 * @param description how the items read in the ledger; when null, {@link #describe()} names them by type
 * @param fromProfile the id of the giver's RoyalSkyblock profile, or null when unknown
 * @param toProfile   the same for the receiver
 */
public record ItemTransfer(UUID from, String fromName, UUID to, String toName, String source,
                           List<ItemStack> items, String description, String note,
                           String fromProfile, String toProfile) {

    public ItemTransfer {
        List<ItemStack> kept = new ArrayList<>();
        if (items != null) {
            for (ItemStack stack : items) {
                if (stack != null && stack.getAmount() > 0 && !stack.getType().isAir()) {
                    kept.add(stack);
                }
            }
        }
        items = List.copyOf(kept);
        source = source == null || source.isBlank() ? Sources.OTHER : source;
        fromProfile = Profiles.known(fromProfile);
        toProfile = Profiles.known(toProfile);
    }

    /** A transfer whose profiles are not known. */
    public ItemTransfer(UUID from, String fromName, UUID to, String toName, String source, List<ItemStack> items,
                        String description, String note) {
        this(from, fromName, to, toName, source, items, description, note, null, null);
    }

    public static ItemTransfer of(UUID from, String fromName, UUID to, String toName, String source,
                                  Collection<ItemStack> items) {
        return new ItemTransfer(from, fromName, to, toName, source,
                items == null ? List.of() : new ArrayList<>(items), null, null);
    }

    /** The same transfer with the caller's own wording for the items (names, enchantments, contents). */
    public ItemTransfer description(String description) {
        return new ItemTransfer(from, fromName, to, toName, source, items, description, note, fromProfile, toProfile);
    }

    public ItemTransfer note(String note) {
        return new ItemTransfer(from, fromName, to, toName, source, items, description, note, fromProfile, toProfile);
    }

    /** The profiles the items left and reached, each null when unknown. */
    public ItemTransfer profiles(String fromProfile, String toProfile) {
        return new ItemTransfer(from, fromName, to, toName, source, items, description, note, fromProfile, toProfile);
    }

    /**
     * Whether there is anything to record: two different players, or two profiles of one player, and at least one
     * item (or a description of them).
     */
    public boolean valid() {
        return from != null && to != null && (!from.equals(to) || Profiles.differ(fromProfile, toProfile))
                && (!items.isEmpty() || (description != null && !description.isBlank()));
    }

    /** The items as text: the caller's description, or {@code 12x DIAMOND, 1x NETHERITE_SWORD}. */
    public String describe() {
        if (description != null && !description.isBlank()) {
            return description;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ItemStack stack : items) {
            counts.merge(stack.getType().name(), stack.getAmount(), Integer::sum);
        }
        return summary(counts);
    }

    /** {@code 12x DIAMOND, 1x NETHERITE_SWORD} from amounts by item name, in the order given. */
    public static String summary(Map<String, Integer> counts) {
        StringJoiner joined = new StringJoiner(", ");
        counts.forEach((name, amount) -> joined.add(amount + "x " + name));
        return joined.toString();
    }
}
