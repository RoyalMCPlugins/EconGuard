package com.mystipixel.econguard.service;

import org.bukkit.inventory.ItemStack;

import java.util.List;

/** Puts a price on items that changed hands. */
public interface ItemValuer {

    /** What one of this item is worth, or {@link Double#NaN} when nobody can say. */
    double unitValue(ItemStack stack);

    /** {@link #unitValue} without a passing swing of the market. */
    default double steadyValue(ItemStack stack) {
        return unitValue(stack);
    }

    /** {@link #worth} by {@link #steadyValue}. */
    default ItemWorth steadyWorth(List<ItemStack> stacks) {
        return total(stacks, this::steadyValue);
    }

    /** The worth of a pile of stacks: priced stacks added up, the rest counted. */
    default ItemWorth worth(List<ItemStack> stacks) {
        return total(stacks, this::unitValue);
    }

    private static ItemWorth total(List<ItemStack> stacks, java.util.function.ToDoubleFunction<ItemStack> price) {
        double value = 0;
        int unvalued = 0;
        for (ItemStack stack : stacks) {
            double unit;
            try {
                unit = price.applyAsDouble(stack);
            } catch (RuntimeException | LinkageError failed) {
                unit = Double.NaN;
            }
            if (Double.isFinite(unit) && unit >= 0) {
                value += unit * stack.getAmount();
            } else {
                unvalued++;
            }
        }
        return new ItemWorth(value, unvalued);
    }
}
