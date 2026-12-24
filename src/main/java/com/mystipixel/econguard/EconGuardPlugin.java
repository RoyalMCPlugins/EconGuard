package com.mystipixel.econguard;

import com.mystipixel.econguard.api.EconGuardAPI;
import com.mystipixel.econguard.command.EconGuardCommand;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.service.Alerter;
import com.mystipixel.econguard.service.AbuseMonitor;
import com.mystipixel.econguard.service.EconGuardService;
import com.mystipixel.econguard.data.Ledger;
import org.bukkit.command.PluginCommand;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import java.util.Locale;

import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.plugin.java.JavaPlugin;

public final class EconGuardPlugin extends JavaPlugin implements Listener {

    // identifies this plugin's bStats project, not the server, so it isn't configurable
    private static final int BSTATS_PLUGIN_ID = 32736;
    private Ledger ledger;
    private AbuseMonitor monitor;
    private EconGuardService service;
    private MessageManager messages;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        new com.mystipixel.econguard.config.ConfigValidator(this).validate();
        this.messages = new MessageManager(this);

        this.ledger = new Ledger(this);
        if (!ledger.connect()) {
            getLogger().severe("Could not open the EconGuard database. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Alerter alerter = new Alerter(this);
        this.monitor = new AbuseMonitor(this, ledger, alerter, messages);
        this.service = new EconGuardService(this, ledger, monitor,
                new com.mystipixel.econguard.service.ItemPrices(this));

        getServer().getServicesManager().register(EconGuardAPI.class, service, this, ServicePriority.Normal);

        getServer().getScheduler().runTaskTimerAsynchronously(this, ledger::flush, 20L, 20L);
        getServer().getScheduler().runTaskTimer(this, monitor::sweep, 6000L, 6000L);
        if (ledger.shared()) {
            // flags raised or cleared on other servers sharing the database reach this server's trade checks
            long refreshTicks = Math.max(1L, getConfig().getLong("storage.refresh-seconds", 5L)) * 20L;
            getServer().getScheduler().runTaskTimerAsynchronously(this, ledger::refreshFlags, refreshTicks, refreshTicks);
        }

        PluginCommand command = getCommand("econguard");
        if (command != null) {
            EconGuardCommand handler = new EconGuardCommand(this, service, messages);
            command.setExecutor(handler);
            command.setTabCompleter(handler);
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getOnlinePlayers().forEach(monitor::joined);
        reportPayments();
        pruneLedger();
        setupMetrics();
        getLogger().info("EconGuard enabled. Economy audit + anti-abuse core is active.");
    }

    @Override
    public void onDisable() {
        if (service != null) {
            getServer().getServicesManager().unregister(EconGuardAPI.class, service);
        }
        if (monitor != null) {
            monitor.savePlaying();
            monitor.close();
        }
        if (ledger != null) {
            ledger.close();
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (monitor != null) {
            monitor.left(event.getPlayer());
        }
    }

    // staff joining after a flag was raised would otherwise miss it; delayed to land after the join noise
    @EventHandler
    public void onPlayerJoin(org.bukkit.event.player.PlayerJoinEvent event) {
        if (monitor == null || ledger == null) {
            return;
        }
        var player = event.getPlayer();
        monitor.joined(player);
        if (!getConfig().getBoolean("notify-staff", true)) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            int pending = ledger.flaggedCount();
            if (pending > 0 && player.isOnline() && player.hasPermission("econguard.alerts")) {
                messages.send(player, "alerts.join-pending", "count", String.valueOf(pending));
            }
        }, 40L);
    }

    // Each reporter class names its plugin's types, so it is only touched when that plugin is there.
    private void reportPayments() {
        if (payEvent("Essentials", "EssentialsX", "net.essentialsx.api.v2.events.TransactionEvent", "essentials-pay")) {
            getServer().getPluginManager().registerEvents(new com.mystipixel.econguard.hooks.EssentialsPayReporter(
                    service, () -> getConfig().getBoolean("integrations.essentials-pay", true)), this);
        }
        if (payEvent("EcoBits", "EcoBits", "com.willfp.ecobits.events.CurrencyGainEvent", "ecobits-pay")) {
            getServer().getPluginManager().registerEvents(new com.mystipixel.econguard.hooks.EcoBitsPayReporter(
                    service, () -> getConfig().getBoolean("integrations.ecobits-pay", true)), this);
        }
    }

    // Bukkit only logs an error for a listener whose event class is missing, so look before registering.
    private boolean payEvent(String pluginName, String shown, String eventClass, String setting) {
        var other = getServer().getPluginManager().getPlugin(pluginName);
        if (other == null) {
            return false;
        }
        try {
            Class.forName(eventClass, false, other.getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError old) {
            getLogger().warning("This " + shown + " version has no " + eventClass.substring(eventClass.lastIndexOf('.') + 1)
                    + "; its pay transfers are not reported.");
            return false;
        }
        getLogger().info(shown + " detected: pay transfers are reported to the ledger"
                + (getConfig().getBoolean("integrations." + setting, true) ? "." : " once integrations." + setting + " is true."));
        return true;
    }

    private void pruneLedger() {
        int maxPerPlayer = getConfig().getInt("database.max-rows-per-player", 500);
        if (maxPerPlayer <= 0) {
            return;
        }
        // at startup, then daily: the ledger keeps growing between restarts
        getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
            int removed = ledger.prune(maxPerPlayer);
            if (removed > 0) {
                getLogger().info("Pruned " + removed + " old ledger rows (keeping newest " + maxPerPlayer + " per player).");
            }
        }, 1L, 20L * 60L * 60L * 24L);
    }
    // owners opt out globally in plugins/bStats/config.yml
    private void setupMetrics() {
        Metrics metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("storage_backend",
                () -> getConfig().getString("storage.type", "SQLITE").toUpperCase(Locale.ROOT)));
    }

}
