package com.mystipixel.econguard.service;

import com.mystipixel.royalcommon.hooks.RoyalItemsCheck;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Prices from the places an owner already keeps them, first answer wins: the {@code item-values} table
 * in EconGuard's config, then RoyalBazaar's current price. Enchanted, renamed or damaged gear, filled
 * containers and custom items nobody listed have no price here and are never guessed. Main thread only.
 */
public final class ItemPrices implements ItemValuer {

    private final JavaPlugin plugin;
    // eco's custom item lookup, found the first time an item is valued so eco has finished enabling
    private Method ecoCustomItem;
    private Method ecoKey;
    private boolean ecoLooked;
    private final RoyalItemsCheck royalItems = new RoyalItemsCheck();
    private boolean bazaarWarned;

    public ItemPrices(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public double unitValue(ItemStack stack) {
        return value(stack, false);
    }

    @Override
    public double steadyValue(ItemStack stack) {
        return value(stack, true);
    }

    private double value(ItemStack stack, boolean steady) {
        if (stack == null || stack.getType().isAir()) {
            return Double.NaN;
        }
        ConfigurationSection table = plugin.getConfig().getConfigurationSection("item-values");
        String custom = customId(stack);
        if (custom != null) {
            // a custom item is worth what its own id says, never what its base material is
            double listed = listed(table, custom);
            return Double.isFinite(listed) ? listed : bazaar(stack, steady);
        }
        // exactly the plain item, or RoyalItems' dressing of it; anything renamed, enchanted, damaged, trimmed,
        // filled or tagged by another plugin is a different thing
        if (!royalItems.isPlain(stack)) {
            return bazaar(stack, steady);
        }
        double listed = listed(table, stack.getType().name());
        return Double.isFinite(listed) ? listed : bazaar(stack, steady);
    }

    // keys are matched without regard to case or a minecraft: prefix
    private static double listed(ConfigurationSection table, String id) {
        if (table == null) {
            return Double.NaN;
        }
        for (String key : table.getKeys(false)) {
            if (normal(key).equals(normal(id))) {
                double value = table.getDouble(key, Double.NaN);
                return value >= 0 ? value : Double.NaN;
            }
        }
        return Double.NaN;
    }

    static String normal(String id) {
        String lower = id.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("minecraft:") ? lower.substring("minecraft:".length()) : lower;
    }

    private String customId(ItemStack stack) {
        if (!ecoLooked && Bukkit.getPluginManager().isPluginEnabled("eco")) {
            ecoLooked = true;
            try {
                // through eco's own class loader: Paper warns about a class taken from a plugin not declared
                // as a dependency
                ClassLoader eco = Bukkit.getPluginManager().getPlugin("eco").getClass().getClassLoader();
                Method lookup = Class.forName("com.willfp.eco.core.items.Items", true, eco)
                        .getMethod("getCustomItem", ItemStack.class);
                ecoKey = Class.forName("com.willfp.eco.core.items.CustomItem", true, eco).getMethod("getKey");
                ecoCustomItem = lookup;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError noEco) {
                ecoCustomItem = null;
            }
        }
        if (ecoCustomItem == null) {
            return null;
        }
        try {
            Object item = ecoCustomItem.invoke(null, stack);
            return item == null ? null : String.valueOf(ecoKey.invoke(item));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
            return null;
        }
    }

    // RoyalBazaar's mid price for the listing that sells this exact item. It matches the way its own
    // sell does, so an enchanted or renamed item is not mistaken for the plain one.
    private double bazaar(ItemStack stack, boolean steady) {
        if (!plugin.getConfig().getBoolean("detection.item-transfers.bazaar-prices", true)
                || !Bukkit.isPrimaryThread()) {
            return Double.NaN;
        }
        try {
            Object api = service("com.mystipixel.royalbazaar.api.BazaarApi");
            Object market = service("com.mystipixel.royalbazaar.api.BazaarMarket");
            if (api == null || market == null) {
                return Double.NaN;
            }
            Object id = api.getClass().getMethod("listing", ItemStack.class).invoke(api, stack);
            if (id == null) {
                return Double.NaN;
            }
            Class<?> marketType = Class.forName("com.mystipixel.royalbazaar.api.BazaarMarket", false,
                    market.getClass().getClassLoader());
            Object listing = marketType.getMethod("listing", String.class).invoke(market, id);
            if (listing == null) {
                return Double.NaN;
            }
            double price = ((Number) listing.getClass().getMethod("price").invoke(listing)).doubleValue();
            if (!steady) {
                return price > 0 && Double.isFinite(price) ? price : Double.NaN;
            }
            return near(price, base(listing),
                    plugin.getConfig().getDouble("detection.item-transfers.bazaar-price-swing", 0.5));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
            if (!bazaarWarned) {
                bazaarWarned = true;
                plugin.getLogger().warning("Could not read RoyalBazaar prices for item values: " + failed);
            }
            return Double.NaN;
        }
    }

    // the price the owner gave the item; NaN on a RoyalBazaar that does not tell
    private static double base(Object listing) throws ReflectiveOperationException {
        try {
            return ((Number) listing.getClass().getMethod("base").invoke(listing)).doubleValue();
        } catch (NoSuchMethodException older) {
            return Double.NaN;
        }
    }

    /**
     * The current price, held within {@code swing} of the base price (0.5: from half to one and a half times
     * it). NaN when there is no usable price.
     */
    static double near(double price, double base, double swing) {
        if (!(price > 0) || !Double.isFinite(price)) {
            return Double.NaN;
        }
        if (!(base > 0) || !Double.isFinite(base) || Double.isNaN(swing)) {
            return price;
        }
        double room = Math.max(0, swing);
        return Math.max(base * Math.max(0, 1 - room), Math.min(base * (1 + room), price));
    }

    private static Object service(String className) {
        for (Class<?> known : Bukkit.getServicesManager().getKnownServices()) {
            if (known.getName().equals(className)) {
                RegisteredServiceProvider<?> provider = Bukkit.getServicesManager().getRegistration(known);
                return provider == null ? null : provider.getProvider();
            }
        }
        return null;
    }
}
