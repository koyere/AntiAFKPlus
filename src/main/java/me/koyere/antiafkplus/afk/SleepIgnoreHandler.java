package me.koyere.antiafkplus.afk;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import me.koyere.antiafkplus.AntiAFKPlus;
import me.koyere.antiafkplus.platform.PlatformScheduler;

/**
 * Leaves AFK players out of the sleeping-player count used to skip the night
 * (config key {@code ignore-afk-players-for-sleep}).
 *
 * <p>Built on {@link Player#setSleepingIgnored(boolean)}: the server treats a player with that
 * flag as if they were in bed, which also applies to the {@code playersSleepingPercentage}
 * gamerule. At least one player must actually be in bed for the night to be skipped.</p>
 *
 * <p><b>Ownership.</b> The flag is shared with other plugins (vanish plugins, EssentialsX). It is
 * only set when it is currently {@code false}, and only cleared for players this handler set it
 * on. If another plugin clears it while the player is AFK, ownership is dropped instead of setting
 * it again, so the two plugins never fight over it. Ownership is bound to the player's entity id,
 * which changes on every login, so a flag set by another plugin in a later session is never
 * touched. Known limitation: if another plugin sets the flag on a player after this handler did,
 * restoring it clears theirs too; Bukkit offers no way to tell the two apart.</p>
 *
 * <p><b>Threading.</b> Besides setting the flag, the server recalculates the world's sleeping
 * players, so the call must run on the thread that owns the player: the main thread on
 * Bukkit/Spigot/Paper, or the player's region thread on Folia. Calls from any other thread are
 * rescheduled, and a call that would still run on the wrong thread is skipped rather than risked.
 * The state to apply is always re-evaluated when the call actually runs, so a delayed call can
 * never apply an outdated decision.</p>
 *
 * <p><b>Failure handling.</b> Errors are logged and never propagate into AFK detection. If the
 * server does not implement the method, the feature disables itself for the rest of the session.</p>
 */
final class SleepIgnoreHandler {

    private final AntiAFKPlus plugin;
    private final AFKManager afkManager;

    /** Players whose flag was set by this handler, mapped to the entity id it was set on. */
    private final Map<UUID, Integer> ownedFlags = new ConcurrentHashMap<>();

    private volatile boolean unsupported = false;
    private final AtomicBoolean failureLogged = new AtomicBoolean(false);
    private final AtomicBoolean threadCheckFailureLogged = new AtomicBoolean(false);

    SleepIgnoreHandler(AntiAFKPlus plugin, AFKManager afkManager) {
        this.plugin = plugin;
        this.afkManager = afkManager;
    }

    /**
     * Brings the player's flag in line with their current AFK state and the configuration.
     * Safe to call from any thread and any number of times.
     */
    void update(Player player) {
        if (player == null || unsupported) {
            return;
        }
        // Nothing to apply and nothing of ours to restore: skip scheduling entirely.
        if (!isFeatureEnabled() && !ownedFlags.containsKey(player.getUniqueId())) {
            return;
        }
        runOnOwningThread(player, () -> reconcile(player));
    }

    /**
     * Ends ownership for a player whose AFK data is being cleared (join, quit, kick).
     * The bookkeeping entry is removed immediately so it cannot outlive the session even when the
     * restore itself cannot run (e.g. the player's scheduler is already retired on quit).
     */
    void release(Player player) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        Integer ownedEntityId = ownedFlags.remove(uuid);
        if (ownedEntityId == null || unsupported) {
            return;
        }
        runOnOwningThread(player, () -> {
            // Re-owned in the meantime (player went AFK again): the newer state wins.
            if (ownedFlags.containsKey(uuid)) {
                return;
            }
            clearFlag(player, ownedEntityId);
        });
    }

    /** Re-evaluates every online player after a configuration reload. */
    void reload() {
        if (unsupported) {
            return;
        }
        try {
            for (Player player : Bukkit.getOnlinePlayers()) {
                update(player);
            }
        } catch (RuntimeException e) {
            logFailure("re-evaluating players after reload", e);
        }
    }

    /**
     * Restores every flag set by this handler. Runs while the plugin is being disabled, after the
     * scheduler has stopped, so it only acts where it can run synchronously on the correct thread.
     * On Folia nothing is touched: there is no safe thread to do it from at this point, and the
     * flag is not saved with player data, so it is gone once the player reconnects.
     */
    void shutdown() {
        try {
            if (!unsupported && !isFolia() && Bukkit.isPrimaryThread()) {
                for (Map.Entry<UUID, Integer> entry : ownedFlags.entrySet()) {
                    Player player = Bukkit.getPlayer(entry.getKey());
                    if (player != null) {
                        clearFlag(player, entry.getValue());
                    }
                }
            }
        } catch (RuntimeException e) {
            logFailure("restoring flags on shutdown", e);
        } finally {
            ownedFlags.clear();
        }
    }

    // ------------------------------------------------------------------------------------------

    /** Must run on the player's owning thread. */
    private void reconcile(Player player) {
        if (unsupported) {
            return;
        }
        UUID uuid = player.getUniqueId();
        try {
            if (!player.isOnline()) {
                ownedFlags.remove(uuid);
                return;
            }

            int entityId = player.getEntityId();
            Integer ownedEntityId = ownedFlags.get(uuid);
            if (ownedEntityId != null && ownedEntityId != entityId) {
                // Left over from a previous session; that entity no longer exists.
                ownedFlags.remove(uuid);
                ownedEntityId = null;
            }

            boolean shouldIgnore = isFeatureEnabled() && afkManager.isAFK(player);
            boolean currentlyIgnored = player.isSleepingIgnored();

            if (shouldIgnore) {
                if (ownedEntityId != null) {
                    if (!currentlyIgnored) {
                        // Another plugin cleared it while we owned it: respect that decision.
                        ownedFlags.remove(uuid);
                    }
                    return;
                }
                if (currentlyIgnored) {
                    return; // Set by another plugin; not ours to manage.
                }
                player.setSleepingIgnored(true);
                ownedFlags.put(uuid, entityId);
                plugin.debug("Sleep: " + player.getName() + " is AFK and no longer counts for skipping the night.");
            } else if (ownedEntityId != null) {
                ownedFlags.remove(uuid);
                if (currentlyIgnored) {
                    player.setSleepingIgnored(false);
                    plugin.debug("Sleep: " + player.getName() + " counts for skipping the night again.");
                }
            }
        } catch (LinkageError | UnsupportedOperationException e) {
            markUnsupported(e);
        } catch (RuntimeException e) {
            logFailure("updating the sleep flag of " + player.getName(), e);
        }
    }

    /** Must run on the player's owning thread. Only clears the flag on the entity it was set on. */
    private void clearFlag(Player player, int ownedEntityId) {
        try {
            if (!player.isOnline() || player.getEntityId() != ownedEntityId) {
                return;
            }
            if (player.isSleepingIgnored()) {
                player.setSleepingIgnored(false);
                plugin.debug("Sleep: restored the sleep flag of " + player.getName() + ".");
            }
        } catch (LinkageError | UnsupportedOperationException e) {
            markUnsupported(e);
        } catch (RuntimeException e) {
            logFailure("restoring the sleep flag of " + player.getName(), e);
        }
    }

    private void runOnOwningThread(Player player, Runnable action) {
        try {
            if (!isFolia()) {
                if (Bukkit.isPrimaryThread()) {
                    action.run();
                    return;
                }
                PlatformScheduler scheduler = plugin.getPlatformScheduler();
                if (scheduler != null && plugin.isEnabled()) {
                    scheduler.runTask(action);
                }
                return;
            }

            if (isOwnedByCurrentRegion(player)) {
                action.run();
                return;
            }
            PlatformScheduler scheduler = plugin.getPlatformScheduler();
            if (scheduler != null && plugin.isEnabled()) {
                // The scheduler may fall back to a non-region thread if the entity scheduler is
                // unavailable, so ownership is checked again when the task actually runs.
                scheduler.runTaskForEntity(player, () -> {
                    if (isOwnedByCurrentRegion(player)) {
                        action.run();
                    } else {
                        plugin.debug("Sleep: skipped an update for " + player.getName()
                                + " because it did not run on the player's region thread.");
                    }
                });
            }
        } catch (RuntimeException e) {
            logFailure("scheduling a sleep flag update for " + player.getName(), e);
        }
    }

    private boolean isOwnedByCurrentRegion(Player player) {
        try {
            return Bukkit.isOwnedByCurrentRegion(player);
        } catch (LinkageError | RuntimeException e) {
            // Without a reliable thread check, do nothing rather than risk a cross-thread write.
            if (threadCheckFailureLogged.compareAndSet(false, true)) {
                plugin.getLogger().warning("Could not verify the region thread for the AFK sleep "
                        + "feature (" + e.getClass().getSimpleName() + "). AFK players will keep "
                        + "counting for skipping the night on this server.");
            }
            return false;
        }
    }

    private boolean isFolia() {
        PlatformScheduler scheduler = plugin.getPlatformScheduler();
        return scheduler != null && scheduler.supportsFolia();
    }

    private boolean isFeatureEnabled() {
        return plugin.getConfigManager() != null && plugin.getConfigManager().isAfkIgnoredForSleep();
    }

    private void markUnsupported(Throwable e) {
        unsupported = true;
        ownedFlags.clear();
        plugin.getLogger().warning("This server does not support excluding players from the sleep "
                + "count (" + e.getClass().getSimpleName() + "). 'ignore-afk-players-for-sleep' "
                + "has been turned off until the next restart.");
    }

    private void logFailure(String context, RuntimeException e) {
        if (failureLogged.compareAndSet(false, true)) {
            plugin.getLogger().warning("AFK sleep feature: error while " + context + ": " + e
                    + ". AFK detection is not affected. Further errors of this kind are only "
                    + "shown with debug enabled.");
        } else {
            plugin.debug("Sleep: error while " + context + ": " + e);
        }
    }
}
