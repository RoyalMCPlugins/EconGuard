package com.mystipixel.econguard.service;

import com.mystipixel.econguard.api.MoneyEvent;
import com.mystipixel.econguard.data.CoopBank;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What RoyalSkyblock says about profiles. Without it every answer is "no" or "unknown", and EconGuard works as on
 * any other server. It is asked each time, so it does not matter which of the two plugins starts first.
 */
public final class SkyblockProfiles {

    private static final long READ_SECONDS = 3;
    // an RCON command is answered on the main thread
    private static final long READ_SECONDS_ON_MAIN = 1;

    private final JavaPlugin plugin;
    private final Skyblock skyblock;
    private final AtomicBoolean warned = new AtomicBoolean();

    public SkyblockProfiles(JavaPlugin plugin, Skyblock skyblock) {
        this.plugin = plugin;
        this.skyblock = skyblock;
    }

    /** Whether RoyalSkyblock is on this server. */
    public boolean present() {
        return skyblock.state() != Skyblock.State.ABSENT;
    }

    /** The id of the profile an online player is on right now, or null when that is not known. */
    public String active(UUID player) {
        UUID profile = player == null ? null : skyblock.activeProfile(player);
        return profile == null ? null : profile.toString();
    }

    /** The player moved money between two profiles of their own. */
    boolean isOwnMoney(MoneyEvent event) {
        return event.player().equals(event.counterparty()) && present();
    }

    /** Coop bank money another member had put in. It belongs to the coop, so taking it out is no payment. */
    boolean isCoopShare(MoneyEvent event) {
        return CoopBank.isShare(event) && !event.player().equals(event.counterparty()) && present();
    }

    /** Runs {@code then} on the main thread if this is an Ironman profile of the player. Call it on the main thread. */
    void ifIronman(UUID player, String profile, Runnable then) {
        if (profile == null || !present()) {
            return;
        }
        String gamemode = skyblock.gamemode(player);
        if (gamemode != null && profile.equalsIgnoreCase(active(player))) {
            if (SkyblockProfile.IRONMAN.equalsIgnoreCase(gamemode)) {
                then.run();
            }
            return;
        }
        // offline, or on another profile: a sale paid out while the seller was away
        skyblock.profilesOf(player).thenAccept(profiles -> {
            if (profiles.stream().anyMatch(own -> own.ironman() && own.id().toString().equalsIgnoreCase(profile))) {
                try {
                    plugin.getServer().getScheduler().runTask(plugin, then);
                } catch (IllegalPluginAccessException | IllegalStateException disabled) {
                    // shutting down
                }
            }
        }).exceptionally(unread -> {
            if (warned.compareAndSet(false, true)) {
                plugin.getLogger().warning("RoyalSkyblock could not say whether " + player + "'s profile " + profile
                        + " is Ironman, so staff are not told what it received. Later cases are not logged. "
                        + unread.getMessage());
            }
            return null;
        });
    }

    /**
     * These players' profiles by id. Empty, or without some of them, when they cannot be read. Blocks for a few
     * seconds at most.
     */
    public Map<String, SkyblockProfile> of(Set<UUID> players) {
        Map<String, SkyblockProfile> found = new HashMap<>();
        if (!present()) {
            return found;
        }
        List<CompletableFuture<List<SkyblockProfile>>> answers = players.stream().map(skyblock::profilesOf).toList();
        try {
            CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new)).get(
                    Bukkit.isPrimaryThread() ? READ_SECONDS_ON_MAIN : READ_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unread) {
            // the ids are shown for those
        }
        for (CompletableFuture<List<SkyblockProfile>> answer : answers) {
            if (answer.isDone() && !answer.isCompletedExceptionally()) {
                for (SkyblockProfile profile : answer.join()) {
                    found.put(profile.id().toString(), profile);
                }
            }
        }
        return found;
    }
}
