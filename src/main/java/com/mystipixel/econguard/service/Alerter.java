package com.mystipixel.econguard.service;

import com.mystipixel.econguard.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Routes anti-abuse alerts to the console, online staff (econguard.alerts), and an optional webhook. */
public final class Alerter {
    private static final String TAG = "[EconGuard]";

    private final JavaPlugin plugin;
    private final DiscordWebhook webhook;

    public Alerter(JavaPlugin plugin, DiscordWebhook webhook) {
        this.plugin = plugin;
        this.webhook = webhook;
    }

    public void alert(String message) {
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
        webhook.send(plain.startsWith(TAG) ? plain : TAG + " " + plain);
    }
}
