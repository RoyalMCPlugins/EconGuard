package com.mystipixel.econguard;

import com.mystipixel.econguard.api.EconGuardAPI;
import com.mystipixel.econguard.command.EconGuardCommand;
import com.mystipixel.econguard.message.MessageManager;
import com.mystipixel.econguard.service.Alerter;
import com.mystipixel.econguard.service.AbuseMonitor;
import com.mystipixel.econguard.service.DiscordWebhook;
import com.mystipixel.econguard.service.EconGuardService;
import com.mystipixel.econguard.service.EconomyDigest;
import com.mystipixel.econguard.service.SkyblockProfiles;
import com.mystipixel.econguard.data.LinkedAccounts;
import com.mystipixel.econguard.data.Ledger;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.hooks.RoyalSkyblockHook;
import com.mystipixel.royalcommon.util.Startup;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import java.io.IOException;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.plugin.java.JavaPlugin;

public final class EconGuardPlugin extends JavaPlugin implements Listener {

    // identifies this plugin's bStats project, not the server, so it isn't configurable
    private static final int BSTATS_PLUGIN_ID = 32736;
    private ConfigFile config;
    // the storage section the plugin started with; later edits to it wait for a restart
    private Map<String, Object> storageAtStart = Map.of();
    private DiscordWebhook webhook;
    private DiscordWebhook flagWebhook;
    private DiscordWebhook digestWebhook;
    private EconomyDigest digest;
    private Ledger ledger;
    private AbuseMonitor monitor;
    private SkyblockProfiles profiles;
    private EconGuardService service;
    private LinkedAccounts linked;
    private MessageManager messages;

    @Override
    public void onEnable() {
        this.config = ConfigFile.of(this, "config.yml").build();
        try {
            config.load();
            addNewSettings();
        } catch (BadYamlException broken) {
            // on the shipped defaults the ledger could land in the wrong database
            Startup.fail(this, "Could not start", broken);
            return;
        }
        this.storageAtStart = storage();
        new com.mystipixel.econguard.config.ConfigValidator(this).validate();
        this.messages = new MessageManager(this);

        this.ledger = new Ledger(this);
        if (!ledger.connect()) {
            getLogger().severe("Could not open the EconGuard database. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.webhook = new DiscordWebhook("alerts", () -> getConfig().getString("discord-webhook", ""), getLogger());
        this.flagWebhook = new DiscordWebhook("flags", () -> orAlerts("discord-flag-webhook"), getLogger());
        Alerter alerter = new Alerter(this, webhook, flagWebhook);
        // RoyalSkyblock is not in softdepend: it names EconGuard in its own, and it is only asked when needed
        this.profiles = new SkyblockProfiles(this, new RoyalSkyblockHook(this));
        this.monitor = new AbuseMonitor(this, ledger, alerter, messages, profiles);
        this.linked = new LinkedAccounts(this, ledger, Clock.systemUTC());
        this.service = new EconGuardService(this, ledger, monitor, linked,
                new com.mystipixel.econguard.service.ItemPrices(this));

        this.digestWebhook = new DiscordWebhook("the economy report", () -> orAlerts("economy.digest-webhook"), getLogger());
        this.digest = new EconomyDigest(this, ledger, messages, digestWebhook, Clock.systemDefaultZone());

        getServer().getServicesManager().register(EconGuardAPI.class, service, this, ServicePriority.Normal);

        getServer().getScheduler().runTaskTimerAsynchronously(this, ledger::flush, 20L, 20L);
        getServer().getScheduler().runTaskTimer(this, monitor::sweep, 6000L, 6000L);
        if (ledger.shared()) {
            // flags raised or cleared on other servers sharing the database reach this server's trade checks
            long refreshTicks = Math.max(1L, getConfig().getLong("storage.refresh-seconds", 5L)) * 20L;
            getServer().getScheduler().runTaskTimerAsynchronously(this, ledger::refreshFlags, refreshTicks, refreshTicks);
            getServer().getScheduler().runTaskTimerAsynchronously(this, ledger::checkServerId, 20L, 20L * 30L);
        }

        PluginCommand command = getCommand("econguard");
        if (command != null) {
            EconGuardCommand handler = new EconGuardCommand(this, service, messages, digest, profiles);
            command.setExecutor(handler);
            command.setTabCompleter(handler);
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getOnlinePlayers().forEach(player -> {
            monitor.joined(player);
            noteAddress(player);
        });
        reportPayments();
        pruneLedger();
        getServer().getScheduler().runTaskTimerAsynchronously(this, digest::sendIfDue, 20L * 60L, 20L * 60L * 5L);
        setupMetrics();
        getLogger().info("EconGuard enabled. Economy audit + anti-abuse core is active.");
    }

    // a webhook setting of its own, or the one for alerts while that is blank
    private String orAlerts(String setting) {
        String own = getConfig().getString(setting, "");
        return own == null || own.isBlank() ? getConfig().getString("discord-webhook", "") : own;
    }

    private void addNewSettings() throws BadYamlException {
        try {
            MissingKeys.Result added = MissingKeys.in(config).keepAsIs("item-values", "detection.large-transaction-sources").apply();
            if (!added.keys().isEmpty()) {
                getLogger().info("Added new settings to config.yml: " + String.join(", ", added.keys())
                        + " (backup: " + added.backup().getName() + ").");
            }
        } catch (IOException exception) {
            getLogger().warning("Could not add new settings to config.yml, so they use their defaults: "
                    + exception.getMessage());
        }
    }

    // Bukkit's own config falls back to the jar's defaults when the file does not parse, so it is never used
    @Override
    public FileConfiguration getConfig() {
        return config.yaml();
    }

    @Override
    public void reloadConfig() {
        config.reload();
    }

    @Override
    public void saveConfig() {
        throw new UnsupportedOperationException("config.yml belongs to the server owner");
    }

    /** Reloads config.yml and messages.yml, telling the sender about a file that does not parse. */
    public void reload(CommandSender sender) {
        boolean ok = ConfigFile.reloadAll(sender, config, messages.file());
        new com.mystipixel.econguard.config.ConfigValidator(this).validate();
        if (ok) {
            linked.reload();
            messages.send(sender, "reloaded");
        }
        if (!storage().equals(storageAtStart)) {
            messages.send(sender, "reload-storage");
        }
    }

    private Map<String, Object> storage() {
        ConfigurationSection storage = getConfig().getConfigurationSection("storage");
        Map<String, Object> values = new TreeMap<>();
        if (storage != null) {
            storage.getValues(true).forEach((key, value) -> {
                if (!(value instanceof ConfigurationSection)) {
                    values.put(key, value);
                }
            });
        }
        return values;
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
        if (webhook != null) {
            webhook.close();
        }
        if (flagWebhook != null) {
            flagWebhook.close();
        }
        if (digestWebhook != null) {
            digestWebhook.close();
        }
        if (ledger != null) {
            ledger.close();
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (monitor != null) {
            monitor.left(event.getPlayer());
            noteAddress(event.getPlayer());
        }
    }

    // with linked-accounts on: which accounts share a connection
    private void noteAddress(org.bukkit.entity.Player player) {
        if (!linked.enabled() || player.getAddress() == null) {
            return;
        }
        java.net.InetAddress address = player.getAddress().getAddress();
        java.util.UUID uuid = player.getUniqueId();
        String name = player.getName();
        getServer().getScheduler().runTaskAsynchronously(this, () -> linked.seen(uuid, name, address));
    }

    // staff joining after a flag was raised would otherwise miss it; delayed to land after the join noise
    @EventHandler
    public void onPlayerJoin(org.bukkit.event.player.PlayerJoinEvent event) {
        if (monitor == null || ledger == null) {
            return;
        }
        var player = event.getPlayer();
        monitor.joined(player);
        noteAddress(player);
        if (!getConfig().getBoolean("notify-staff", true)) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            int pending = ledger.awaitingReview();
            if (pending > 0 && player.isOnline() && player.hasPermission("econguard.alerts")) {
                messages.send(player, "alerts.join-pending", "count", String.valueOf(pending));
            }
        }, 40L);
    }

    // Each reporter class names its plugin's types, so it is only touched when that plugin is there.
    private void reportPayments() {
        if (payEvent("Essentials", "EssentialsX", "net.essentialsx.api.v2.events.TransactionEvent", "essentials-pay")) {
            getServer().getPluginManager().registerEvents(new com.mystipixel.econguard.hooks.EssentialsPayReporter(
                    service, () -> getConfig().getBoolean("integrations.essentials-pay", true), profiles::active), this);
        }
        if (payEvent("EcoBits", "EcoBits", "com.willfp.ecobits.events.CurrencyGainEvent", "ecobits-pay")) {
            getServer().getPluginManager().registerEvents(new com.mystipixel.econguard.hooks.EcoBitsPayReporter(
                    service, () -> getConfig().getBoolean("integrations.ecobits-pay", true), profiles::active), this);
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
        // at startup, then daily: the ledger keeps growing between restarts
        getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
            // read on each pass, so a reload applies
            int maxPerPlayer = getConfig().getInt("database.max-rows-per-player", 500);
            int removed = ledger.prune(maxPerPlayer, getConfig().getInt("database.retention-days", 0),
                    getConfig().getStringList("database.separate-sources"));
            if (removed > 0) {
                getLogger().info("Pruned " + removed + " old ledger rows.");
            }
            linked.prune();
        }, 1L, 20L * 60L * 60L * 24L);
    }
    // owners opt out globally in plugins/bStats/config.yml
    private void setupMetrics() {
        Metrics metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("storage_backend",
                () -> getConfig().getString("storage.type", "SQLITE").toUpperCase(Locale.ROOT)));
    }

}
