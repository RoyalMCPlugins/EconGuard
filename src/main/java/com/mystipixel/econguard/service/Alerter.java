package com.mystipixel.econguard.service;

import com.mystipixel.econguard.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Routes anti-abuse alerts to the console, online staff (econguard.alerts), and optional webhooks. */
public final class Alerter {
    private static final String TAG = "[EconGuard]";

    private final JavaPlugin plugin;
    private final DiscordWebhook webhook;
    private final DiscordWebhook flagWebhook;

    public Alerter(JavaPlugin plugin, DiscordWebhook webhook, DiscordWebhook flagWebhook) {
        this.plugin = plugin;
        this.webhook = webhook;
        this.flagWebhook = flagWebhook;
    }

    public void alert(String message) {
        announce(message, webhook);
    }

    /** An alert that a player was flagged, which can have a Discord channel of its own. */
    public void flagged(String message) {
        announce(message, flagWebhook);
    }

    private void announce(String message, DiscordWebhook discord) {
        String plain = Text.strip(message);
        plugin.getLogger().warning(plain);
        if (plugin.getConfig().getBoolean("notify-staff", true)) {
            String formatted = Text.color(message);
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.hasPermission("econguard.alerts")) {
                    player.sendMessage(formatted);
                }
            }
        }
        discord.send(plain.startsWith(TAG) ? plain : TAG + " " + plain);
    }
}
