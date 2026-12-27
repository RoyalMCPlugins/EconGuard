package com.mystipixel.econguard.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/** Sanity-checks EconGuard's config on load and warns about settings that would silently misbehave. */
public final class ConfigValidator {
    private final JavaPlugin plugin;

    public ConfigValidator(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void validate() {
        FileConfiguration config = plugin.getConfig();

        long maxAge = config.getLong("young-account.max-age-days", 3L);
        long maxPlay = config.getLong("young-account.max-playtime-hours", 10L);
        if (maxAge <= 0 && maxPlay <= 0) {
            warn("young-account.max-age-days and max-playtime-hours are both <= 0; no account is ever 'young', "
                    + "so the velocity and young-incoming signals can never fire.");
        }

        warnIfNegative("detection.large-transaction", config.getDouble("detection.large-transaction", 100_000_000.0));
        warnIfNegative("detection.young-incoming-transfer", config.getDouble("detection.young-incoming-transfer", 50_000_000.0));
        warnIfNegative("detection.velocity.threshold", config.getDouble("detection.velocity.threshold", 250_000_000.0));
        warnIfNegative("detection.counterparty.threshold", config.getDouble("detection.counterparty.threshold", 500_000_000.0));

        if (config.getLong("detection.velocity.window-minutes", 30L) < 1) {
            warn("detection.velocity.window-minutes is < 1; it will be clamped to 1 minute.");
        }
        if (config.getLong("detection.counterparty.window-minutes", 60L) < 1) {
            warn("detection.counterparty.window-minutes is < 1; it will be clamped to 1 minute.");
        }
        if (config.getInt("database.max-rows-per-player", 500) < 0) {
            warn("database.max-rows-per-player is negative; pruning is effectively disabled.");
        }

        org.bukkit.configuration.ConfigurationSection sources =
                config.getConfigurationSection("detection.large-transaction-sources");
        if (sources != null) {
            for (String key : sources.getKeys(false)) {
                if (!(sources.get(key) instanceof Number)) {
                    warn("detection.large-transaction-sources." + key + " is not a number; large transactions from it"
                            + " are not announced.");
                }
            }
        }
        if (config.getInt("database.retention-days", 0) < 0) {
            warn("database.retention-days is negative; no row is removed for its age.");
        }
        warnIfNegative("detection.item-transfers.alert-value", config.getDouble("detection.item-transfers.alert-value", 0.0));
        double gap = config.getDouble("detection.item-transfers.sale-gap", 0.5);
        if (!(gap > 0 && gap <= 1)) {
            warn("detection.item-transfers.sale-gap must be above 0 and at most 1; 0.5 is used instead.");
        }
        if (config.getBoolean("linked-accounts.enabled", false) && config.getInt("linked-accounts.days", 30) < 1) {
            warn("linked-accounts.days is below 1; 1 is used instead.");
        }
        double swing = config.getDouble("detection.item-transfers.bazaar-price-swing", 0.5);
        if (!(swing >= 0)) {
            warn("detection.item-transfers.bazaar-price-swing must be 0 or more, so it "
                    + (swing < 0 ? "counts as 0." : "is ignored."));
        }
        warnIfNegative("detection.many-payers.threshold", config.getDouble("detection.many-payers.threshold", 50_000_000.0));
        warnIfNegative("detection.returned-items.threshold", config.getDouble("detection.returned-items.threshold", 50_000_000.0));
        if (config.getInt("detection.many-payers.payers", 4) < 2) {
            warn("detection.many-payers.payers is below 2; 2 is used instead.");
        }
        if (config.getLong("detection.ironman-gains.repeat-minutes", 60L) < 1) {
            warn("detection.ironman-gains.repeat-minutes is below 1; 1 is used instead.");
        }
        org.bukkit.configuration.ConfigurationSection values = config.getConfigurationSection("item-values");
        if (values != null) {
            for (String key : values.getKeys(false)) {
                if (!(values.get(key) instanceof Number number) || number.doubleValue() < 0) {
                    warn("item-values." + key + " is not a number of 0 or more; that item stays unpriced.");
                }
            }
        }

        for (String setting : new String[]{"discord-webhook", "discord-flag-webhook", "economy.digest-webhook"}) {
            String webhook = config.getString(setting, "");
            if (webhook != null && !webhook.isBlank() && !webhook.startsWith("http")) {
                warn(setting + " does not look like a URL (should start with https://).");
            }
        }
    }

    private void warnIfNegative(String path, double value) {
        if (value < 0.0) {
            warn(path + " is negative (" + value + "); that signal is effectively disabled.");
        }
    }

    private void warn(String message) {
        plugin.getLogger().warning("Config warning: " + message);
    }
}
