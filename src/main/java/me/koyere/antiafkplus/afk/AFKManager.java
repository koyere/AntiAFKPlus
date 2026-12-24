// AFKManager.java - Enhanced v2.0 with Full Event Integration
package me.koyere.antiafkplus.afk;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import me.koyere.antiafkplus.AntiAFKPlus;
import me.koyere.antiafkplus.api.AntiAFKPlusAPIImpl;
import me.koyere.antiafkplus.compatibility.BedrockCompatibility;
import me.koyere.antiafkplus.api.data.ActivityType;
import me.koyere.antiafkplus.events.PlayerAFKKickEvent;
import me.koyere.antiafkplus.events.PlayerAFKStateChangeEvent;
import me.koyere.antiafkplus.events.PlayerAFKWarningEvent;
import me.koyere.antiafkplus.platform.PlatformScheduler;
import me.koyere.antiafkplus.time.TimeWindowService;
import me.koyere.antiafkplus.time.TimeWindowService.WindowBehavior;
import me.koyere.antiafkplus.utils.AFKLogger;

/**
 * Enhanced AFK Manager v2.0 - Manages AFK detection, state, and voluntary AFK mode
 * with advanced pattern detection, behavioral analysis, and comprehensive event system.
 */
public class AFKManager {

    private static final long ACTIVITY_HISTORY_WINDOW_MS = Duration.ofMinutes(30).toMillis();
    private static final long ACTIVITY_SCORE_WINDOW_MS = Duration.ofMinutes(5).toMillis();
    private static final int MAX_STORED_ACTIVITIES = 512;

    private final AntiAFKPlus plugin;
    private final MovementListener movementListener;
    private PatternDetector patternDetector;

    private final Set<UUID> afkPlayers = new HashSet<>(); // Players currently marked as AFK (auto or manual)
    private final Map<UUID, Set<Integer>> warningsSent = new HashMap<>(); // Tracks warnings sent to avoid spam
    private final Set<UUID> manualAfkUsernames = new HashSet<>(); // Players who used /afk command (stores UUID)
    private final Map<UUID, Long> manualAfkStartTimes = new HashMap<>(); // Tracks when manual AFK started
    // v3.3.1: what put each player into manual AFK, used only for console log lines.
    private final Map<UUID, String> manualAfkLogLabels = new HashMap<>();
    private static final String LOG_SOURCE_API = "API";
    /** Log label used by the /afk command; also tells markAsAFKInternal not to send the auto-AFK title. */
    public static final String LOG_SOURCE_AFK_COMMAND = "/afk command";

    // Enhanced tracking for v2.0
    private final Map<UUID, Long> afkDetectionTimes = new HashMap<>(); // When player was first detected as AFK
    private final Map<UUID, String> afkDetectionReasons = new HashMap<>(); // Why player was marked AFK
    private final Map<UUID, PlayerActivityData> playerActivityData = new HashMap<>(); // Enhanced activity tracking
    private final Map<UUID, Integer> warningCounts = new HashMap<>(); // Count of warnings sent per player
    private final Map<UUID, Long> windowMessageCooldown = new HashMap<>();
    
    // Professional fix: Prevent repeated kick/teleport actions
    private final Set<UUID> playersAlreadyActioned = new HashSet<>(); // Players who already received final AFK action

    /**
     * Short-lived cache of the {@code afk-timeout} WorldGuard region flag, keyed by player.
     * Keeps the region lookup off the per-cycle hot path; see {@link #getRegionAfkTimeout(Player)}.
     */
    private final Map<UUID, CachedRegionTimeout> regionTimeoutCache = new HashMap<>();

    /** How long a cached region flag lookup stays valid. */
    private static final long REGION_FLAG_CACHE_TTL_MS = 2_000L;

    /**
     * Stage indices already executed in the current AFK session, per player.
     * Reset whenever the player becomes active again; see {@link #processStagedActions}.
     */
    private final Map<UUID, Set<Integer>> stagesExecuted = new HashMap<>();

    /**
     * Per-stage countdown warnings already sent in the current session, keyed
     * {@code "<stageIndex>:<warningSeconds>"}. Kept separate from {@link #warningsSent} so the
     * classic {@code afk-warnings} countdown and per-stage countdowns cannot shadow each other.
     */
    private final Map<UUID, Set<String>> stageWarningsSent = new HashMap<>();

    /** Parsed {@code afk-action.stages}, sorted ascending by trigger time. Empty = feature off. */
    private List<StagedAction> stagedActions = Collections.emptyList();

    /**
     * {@code afk-action.stage-settings.independent-timing}.
     *
     * <p>When true the stage timeline is evaluated purely from idle time and does not wait for the
     * player to be flagged AFK by {@code default-afk-time} first.</p>
     */
    private boolean stagesIndependentTiming = true;

    /**
     * {@code afk-action.stage-settings.keep-default-warnings}.
     *
     * <p>When false (the default) the classic {@code afk-warnings} countdown is suppressed while
     * stages are configured, so players only see the messages the stages define.</p>
     */
    private boolean stagesKeepDefaultWarnings = false;

    /**
     * Earliest idle time, in milliseconds, at which the stage timeline can do anything at all —
     * that is, the smallest {@code after-seconds} minus that stage's longest countdown warning.
     *
     * <p>Used as the session-reset threshold. It must account for warnings, otherwise the reset
     * would fire during a stage's own countdown window and the countdown would never be sent.</p>
     */
    private long stagesEarliestTriggerMillis = Long.MAX_VALUE;

    /** Guards the one-time "zone fallback is ambiguous" warning. */
    private boolean zoneFallbackWarningLogged = false;

    /**
     * Players whose AFK flag was set by a {@code MARK_AFK_ONLY} stage rather than by {@code /afk}.
     *
     * <p>{@code MARK_AFK_ONLY} routes through {@link #forceSetManualAFKState(Player, boolean)}, so
     * the player lands in {@link #manualAfkUsernames} and the AFK check loop's early exit for
     * manually-AFK players used to stop the timeline dead — a {@code MARK_AFK_ONLY} stage could
     * only ever be the last one. Tracking who was marked by a stage lets the loop keep advancing
     * the timeline for them, so the action can be used early (e.g. to switch on an AFK tag in TAB)
     * with later stages still firing. It also exempts them from
     * {@code max-afk-duration-seconds}, which is meant for voluntary {@code /afk} sessions.</p>
     *
     * <p>Kept in lockstep with {@link #manualAfkUsernames}: entries are removed in exactly the two
     * places that set is cleared, so the two can never desync and leave a player stuck AFK.</p>
     */
    private final Set<UUID> stageMarkedAfk = new HashSet<>();

    /**
     * v3.0.5: Players whose AFK state was enforced by the PatternDetector
     * (e.g. confined_space, keystroke_timeout). For these players a normal
     * {@link #onPlayerActivity(Player, ActivityType)} call coming from a weak
     * source (a single PlayerMoveEvent, a passive interact, a jump) is NOT
     * enough to leave AFK. Only strong human signals (chat, command,
     * inventory click, fishing, an explicit camera rotation, sprint, sneak)
     * can lift the lock. This prevents the classic AFK-pool / hold-spacebar
     * bypasses: those scenarios produce {@link PlayerMoveEvent}s without any
     * actual player input, which used to immediately reset the AFK state set
     * by the PatternDetector.
     */
    private final Set<UUID> patternEnforcedAfk = new HashSet<>();

    /** v3.3: pattern detection only flags holders of this node as AFK, it never actions them. */
    public static final String PATTERN_MARK_ONLY_PERMISSION = "antiafkplus.patterns.markonly";

    /** v3.3: keeps AFK players out of the sleeping-player count (ignore-afk-players-for-sleep). */
    private final SleepIgnoreHandler sleepIgnoreHandler;

    private PlatformScheduler.ScheduledTask afkCheckTask;
    private Runnable afkCheckBody;
    private int currentAdaptiveIntervalTicks = 0;

    public AFKManager(AntiAFKPlus plugin, MovementListener movementListener) {
        this.plugin = plugin;
        this.movementListener = movementListener;
        this.sleepIgnoreHandler = new SleepIgnoreHandler(plugin, this);
        loadStagedActions();
        if (shouldEnablePatternDetection()) {
            this.patternDetector = new PatternDetector(plugin, movementListener, this);
        }
        startAFKCheckTask();
    }

    private String adaptMsg(Player player, String message) {
        BedrockCompatibility bc = plugin.getBedrockCompatibility();
        return bc != null ? bc.getAdaptedMessage(player, message) : message;
    }

    private void sendSafe(Player player, String message) {
        if (message != null && !message.trim().isEmpty()) {
            player.sendMessage(adaptMsg(player, message));
        }
    }

    private void startAFKCheckTask() {
        if (this.afkCheckTask != null && !this.afkCheckTask.isCancelled()) {
            this.afkCheckTask.cancel();
        }

        int intervalTicks = plugin.getConfigManager().getAfkCheckIntervalSeconds() * 20;
        if (intervalTicks <= 0) {
            plugin.getLogger().warning("AFK Check Interval (afk-check-interval) must be > 0. AFK check task will not start.");
            return;
        }

        this.afkCheckBody = () -> {
                TimeWindowService.WindowEvaluation windowEvaluation = null;
                if (plugin.getTimeWindowService() != null) {
                    windowEvaluation = plugin.getTimeWindowService().evaluate();
                }

                for (Player player : Bukkit.getOnlinePlayers()) {
                    // v3.2.1: isolate each player's processing. A single failure here
                    // (e.g. a COMMAND afk-action whose command throws) must never
                    // propagate out of this repeating task — the scheduler would then
                    // cancel it and freeze AFK detection server-wide until the next
                    // restart, while unrelated tasks (like particles) keep running.
                    try {
                    UUID uuid = player.getUniqueId();

                    if (player.hasPermission("antiafkplus.bypass")) {
                        if (afkPlayers.contains(uuid) || manualAfkUsernames.contains(uuid)) {
                            AFKLogger.logActivity(player.getName() + " has bypass, ensuring AFK state is cleared.");
                            forceSetManualAFKState(player, false);
                        }
                        continue;
                    }

                    List<String> disabledWorlds = plugin.getConfigManager().getDisabledWorlds();
                    List<String> enabledWorlds = plugin.getConfigManager().getEnabledWorlds();
                    String currentWorldName = player.getWorld().getName();

                    // PROFESSIONAL FIX: Clear AFK state when player is in disabled world
                    // This prevents warnings and actions from persisting in disabled worlds
                    if (disabledWorlds.contains(currentWorldName)) {
                        // If player has AFK state, clear it completely
                        if (afkPlayers.contains(uuid) || manualAfkUsernames.contains(uuid)) {
                            AFKLogger.logActivity(player.getName() + " entered disabled world '" + currentWorldName + "', clearing AFK state.");

                            // Clear all AFK-related data
                            unmarkAsAFKInternal(player);
                            forceSetManualAFKState(player, false);
                            playersAlreadyActioned.remove(uuid);
                            warningCounts.remove(uuid);
                            afkDetectionTimes.remove(uuid);
                            afkDetectionReasons.remove(uuid);
                            patternEnforcedAfk.remove(uuid); // v3.0.5
                        }
                        // Clear pending warnings even for players not yet marked AFK — prevents
                        // stale warningsSent entries from suppressing warnings on world return.
                        warningsSent.remove(uuid);
                        stagesExecuted.remove(uuid);
                        stageWarningsSent.remove(uuid);
                        continue;
                    }

                    // If enabled-worlds is configured and player is not in one, clear state
                    if (!enabledWorlds.isEmpty() && !enabledWorlds.contains(currentWorldName)) {
                        if (afkPlayers.contains(uuid) || manualAfkUsernames.contains(uuid)) {
                            AFKLogger.logActivity(player.getName() + " is in non-enabled world '" + currentWorldName + "', clearing AFK state.");

                            unmarkAsAFKInternal(player);
                            forceSetManualAFKState(player, false);
                            playersAlreadyActioned.remove(uuid);
                            warningCounts.remove(uuid);
                            afkDetectionTimes.remove(uuid);
                            afkDetectionReasons.remove(uuid);
                            patternEnforcedAfk.remove(uuid); // v3.0.5
                        }
                        // Clear pending warnings even for players not yet marked AFK — prevents
                        // stale warningsSent entries from suppressing warnings on world return.
                        warningsSent.remove(uuid);
                        stagesExecuted.remove(uuid);
                        stageWarningsSent.remove(uuid);
                        continue;
                    }

                    // Refresh cached activity statistics window
                    refreshPlayerActivityData(player);

                    // Players flagged by a MARK_AFK_ONLY stage deliberately fall through: their
                    // timeline must keep running so later stages still fire, and the voluntary
                    // AFK duration cap does not apply to them.
                    if (manualAfkUsernames.contains(uuid) && !stageMarkedAfk.contains(uuid)) {
                        long voluntaryAfkLimitMillis = plugin.getConfigManager().getMaxVoluntaryAfkTimeSeconds() * 1000L;
                        if (voluntaryAfkLimitMillis > 0 && manualAfkStartTimes.containsKey(uuid)) {
                            long manualAfkDurationMillis = System.currentTimeMillis() - manualAfkStartTimes.get(uuid);
                            if (manualAfkDurationMillis >= voluntaryAfkLimitMillis) {
                                // Fire event for time limit exceeded
                                fireAFKStateChangeEvent(player, PlayerAFKStateChangeEvent.AFKState.AFK_MANUAL,
                                        PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                                        PlayerAFKStateChangeEvent.AFKReason.TIME_LIMIT_EXCEEDED,
                                        "voluntary_time_limit", false);

                                sendSafe(player, plugin.getConfigManager().getMessageVoluntaryAFKLimit());
                                forceSetManualAFKState(player, false);
                            }
                        }
                        continue; // Skip auto AFK checks if manually AFK and not timed out
                    }

                    // Enhanced AFK detection with multiple activity checks
                    boolean shouldBeAFK = performEnhancedAFKCheck(player);
                    boolean applyWindowControls = false;
                    WindowBehavior windowBehavior = WindowBehavior.DEFAULT;
                    long windowExtendMillis = 0L;
                    if (windowEvaluation != null && windowEvaluation.featureEnabled() && windowEvaluation.insideWindow()) {
                        boolean bypass = hasWindowBypass(player, windowEvaluation.bypassPermission());
                        if (!bypass) {
                            applyWindowControls = true;
                            windowBehavior = windowEvaluation.behavior();
                            windowExtendMillis = windowEvaluation.extendMillis();
                        }
                    }

                    if (!shouldBeAFK && plugin.getCountdownSequenceService() != null
                            && plugin.getCountdownSequenceService().isRunning(player)) {
                        long countdownStart = plugin.getCountdownSequenceService().getCountdownStart(player);
                        long lastActivityTs = getLastRecordedActivityTimestamp(player);
                        if (countdownStart > 0 && lastActivityTs <= countdownStart + 50L) {
                            shouldBeAFK = true;
                        }
                    }

                    boolean stagedMode = !stagedActions.isEmpty();
                    boolean independentStages = stagedMode && stagesIndependentTiming;

                    // ---- Staged timeline, decoupled from the AFK flag ----------------------
                    // With independent-timing the timeline is driven purely by idle time, so it is
                    // evaluated here, BEFORE the AFK-flag branches below. Otherwise a first stage
                    // scheduled earlier than default-afk-time could never fire, and every stage
                    // would effectively be delayed until the AFK threshold elapsed.
                    if (independentStages) {
                        long idleMillis = System.currentTimeMillis() - getMostRecentInputTimestamp(player);
                        boolean stagesAllowed = true;

                        if (applyWindowControls) {
                            switch (windowBehavior) {
                                case SKIP_ACTIONS -> stagesAllowed = false;
                                case MESSAGE_ONLY -> {
                                    stagesAllowed = false;
                                    sendWindowMessage(player, windowEvaluation);
                                }
                                // Stage times are measured from last activity, so extend against
                                // the same clock rather than against the AFK detection time.
                                case EXTEND_THRESHOLD -> stagesAllowed =
                                        idleMillis >= Math.max(1000L, windowExtendMillis);
                                default -> { }
                            }
                        }

                        if (stagesAllowed) {
                            processStagedActions(player, idleMillis);
                        }
                        if (!player.isOnline()) {
                            continue; // a KICK / TRANSFER_SERVER stage removed the player
                        }
                    }

                    if (shouldBeAFK) {
                        if (!afkPlayers.contains(uuid)) {
                            String detectionReason = determineAFKReason(player);
                            markAsAFKInternal(player, "auto (" + detectionReason + ")", detectionReason);
                            afkDetectionTimes.put(uuid, System.currentTimeMillis());
                            afkDetectionReasons.put(uuid, detectionReason);
                        }

                        // In independent-stage mode every action decision was already made above;
                        // re-running the window switch here would double-send its message.
                        if (!independentStages) {
                            long timeSinceDetection = System.currentTimeMillis()
                                    - afkDetectionTimes.getOrDefault(uuid, System.currentTimeMillis());
                            boolean canExecuteAction = true;

                            if (applyWindowControls) {
                                switch (windowBehavior) {
                                    case SKIP_ACTIONS -> canExecuteAction = false;
                                    case MESSAGE_ONLY -> {
                                        canExecuteAction = false;
                                        sendWindowMessage(player, windowEvaluation);
                                    }
                                    case EXTEND_THRESHOLD -> {
                                        long required = Math.max(1000L, windowExtendMillis);
                                        canExecuteAction = timeSinceDetection >= required;
                                    }
                                    default -> { }
                                }
                            }

                            if (stagedMode) {
                                // Dependent mode (independent-timing: false): the timeline only
                                // starts once the player has been flagged AFK.
                                if (canExecuteAction) {
                                    processStagedActions(player, timeSinceDetection);
                                }
                            } else if (!playersAlreadyActioned.contains(uuid)) {
                                // Professional fix: Only execute final action once per AFK session.
                                // Only take action if player has been AFK long enough (prevents immediate actions)
                                if (canExecuteAction && timeSinceDetection >= 1000) { // At least 1 second delay for safety
                                    kickPlayerAfterAFK(player, timeSinceDetection);
                                    playersAlreadyActioned.add(uuid); // Mark as actioned to prevent repeated calls
                                }
                            }
                        }
                    } else if (isPatternLocked(player)) {
                        // v3.3 FIX: a pattern-enforced AFK state must not be lifted by this branch.
                        // In an AFK pool the water keeps refreshing the movement timestamp that
                        // performEnhancedAFKCheck() reads, so shouldBeAFK is false on every cycle even
                        // though onPlayerActivity() rejected that movement behind the pattern lock.
                        // Unmarking here made the player flip back to "active" right after detection
                        // and re-run the AFK action on every new detection. Only strong input via
                        // onPlayerActivity() (or an explicit unmark) releases this state.
                    } else {
                        // The classic afk-warnings countdown targets default-afk-time. While a stage
                        // timeline is configured that countdown is unrelated to when anything
                        // actually happens, so it is suppressed unless explicitly kept.
                        if (!applyWindowControls && (!stagedMode || stagesKeepDefaultWarnings)) {
                            checkWarnings(player);
                        }
                        if (afkPlayers.contains(uuid)) {
                            long afkDuration = System.currentTimeMillis() - afkDetectionTimes.getOrDefault(uuid, System.currentTimeMillis());
                            String detectionMethod = afkDetectionReasons.getOrDefault(uuid, "auto_detection");

                            // Fire state change event
                            fireAFKStateChangeEvent(player, PlayerAFKStateChangeEvent.AFKState.AFK_AUTO,
                                    PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                                    determineActivityReason(player), detectionMethod, false);

                            AFKLogger.logAFKExit(player, "auto (activity detected)", afkDuration / 1000L);
                            // A stage-marked player also carries the manual AFK flag; clear it
                            // through the proper path so manualAfkUsernames cannot be left dirty
                            // when onPlayerActivity did not run (e.g. the pattern lock skipped it).
                            if (stageMarkedAfk.contains(uuid)) {
                                // The return from AFK was logged just above; don't log it twice.
                                applyManualAFKState(player, false, null, false);
                            }
                            unmarkAsAFKInternal(player);
                            afkDetectionTimes.remove(uuid);
                            afkDetectionReasons.remove(uuid);
                            warningCounts.remove(uuid);
                            
                            // Professional fix: Clear actioned state when player becomes active again
                            playersAlreadyActioned.remove(uuid);
                            stagesExecuted.remove(uuid);
                            stageWarningsSent.remove(uuid);
                        }
                    }
                    } catch (Throwable t) {
                        plugin.getLogger().warning("[AntiAFKPlus] AFK check failed for "
                                + player.getName() + ": " + t.getMessage());
                    }
                }
            };

        // Use adaptive interval from PerformanceOptimizer when enabled
        if (plugin.getConfig().getBoolean("performance.adaptive-intervals", false)
                && plugin.getPerformanceOptimizer() != null) {
            int adaptive = plugin.getPerformanceOptimizer().getAdaptiveInterval("afk-check");
            if (adaptive > 0) {
                intervalTicks = adaptive;
            }
        }
        currentAdaptiveIntervalTicks = intervalTicks;

        this.afkCheckTask = plugin.getPlatformScheduler()
                .runTaskTimer(afkCheckBody, intervalTicks, intervalTicks);
        // AFK check task started silently
    }

    private boolean shouldEnablePatternDetection() {
        if (plugin.getConfigManager() == null) {
            return false;
        }
        return plugin.getConfigManager().isPatternDetectionModuleEnabled();
    }

    public void handleConfigReload() {
        // Restart the AFK check task so a changed afk-check-interval-seconds takes effect
        // immediately without requiring a full server/plugin restart.
        startAFKCheckTask();

        // Re-parse staged actions and drop per-session bookkeeping that the new configuration
        // may have invalidated (stage indices shift when the list changes).
        // NOTE: this must stay above the pattern-detection block below, which can return early.
        loadStagedActions();
        stagesExecuted.clear();
        stageWarningsSent.clear();
        regionTimeoutCache.clear();
        zoneFallbackWarningLogged = false;
        // Applies a changed ignore-afk-players-for-sleep to players who are already AFK.
        sleepIgnoreHandler.reload();

        boolean enable = shouldEnablePatternDetection();
        if (!enable && this.patternDetector != null) {
            this.patternDetector.shutdown();
            this.patternDetector = null;
            plugin.getLogger().info("Pattern detection disabled via configuration. Analysis stopped.");
            return;
        }

        if (enable && this.patternDetector == null) {
            this.patternDetector = new PatternDetector(plugin, movementListener, this);
            plugin.getLogger().info("Pattern detection enabled via configuration. Analysis started.");
        } else if (enable && this.patternDetector != null) {
            this.patternDetector.reloadFromConfig();
        }
    }

    /**
     * Called by PerformanceOptimizer when the adaptive "afk-check" interval shifts
     * materially. Restarts the task only when the change exceeds 1 second (20 ticks)
     * to prevent churn on every optimizer cycle.
     */
    public void notifyAdaptiveIntervalChanged(int ticks) {
        if (!plugin.getConfig().getBoolean("performance.adaptive-intervals", false)) return;
        if (ticks <= 0 || afkCheckBody == null) return;
        if (Math.abs(ticks - currentAdaptiveIntervalTicks) < 20) return;
        currentAdaptiveIntervalTicks = ticks;
        if (this.afkCheckTask != null && !this.afkCheckTask.isCancelled()) {
            this.afkCheckTask.cancel();
        }
        this.afkCheckTask = plugin.getPlatformScheduler().runTaskTimer(afkCheckBody, ticks, ticks);
    }

    private boolean performEnhancedAFKCheck(Player player) {
        long currentTime = System.currentTimeMillis();
        long afkThresholdMillis = getPlayerAfkTime(player) * 1000L;

        // Check multiple activity indicators
        long lastMovement = movementListener.getLastMovementTimestamp(player);
        long lastHeadRotation = movementListener.getLastHeadRotationTime(player);
        long lastJump = movementListener.getLastJumpTime(player);
        long lastCommand = movementListener.getLastCommandTime(player);

        // Find the most recent activity
        long mostRecentActivity = Math.max(Math.max(lastMovement, lastHeadRotation),
                Math.max(lastJump, lastCommand));

        long timeSinceActivity = currentTime - mostRecentActivity;

        // Check if enough time has passed since last activity
        return timeSinceActivity >= afkThresholdMillis;
    }

    private String determineAFKReason(Player player) {
        long currentTime = System.currentTimeMillis();
        long lastMovement = movementListener.getLastMovementTimestamp(player);
        long lastHeadRotation = movementListener.getLastHeadRotationTime(player);
        long lastJump = movementListener.getLastJumpTime(player);
        long lastCommand = movementListener.getLastCommandTime(player);

        // Determine what type of inactivity caused AFK status
        if (currentTime - lastMovement > getPlayerAfkTime(player) * 1000L) {
            if (currentTime - lastHeadRotation > getPlayerAfkTime(player) * 1000L) {
                return "no_movement_or_rotation";
            }
            return "no_movement";
        } else if (currentTime - lastCommand > getPlayerAfkTime(player) * 1000L * 2) { // Commands have longer threshold
            return "no_commands";
        }

        return "general_inactivity";
    }

    private PlayerAFKStateChangeEvent.AFKReason determineActivityReason(Player player) {
        long currentTime = System.currentTimeMillis();
        long lastMovement = movementListener.getLastMovementTimestamp(player);
        long lastHeadRotation = movementListener.getLastHeadRotationTime(player);
        long lastJump = movementListener.getLastJumpTime(player);
        long lastCommand = movementListener.getLastCommandTime(player);

        // Find most recent activity type
        long mostRecent = Math.max(Math.max(lastMovement, lastHeadRotation), Math.max(lastJump, lastCommand));

        if (mostRecent == lastMovement && (currentTime - lastMovement) < 5000) {
            return PlayerAFKStateChangeEvent.AFKReason.MOVEMENT_DETECTED;
        } else if (mostRecent == lastHeadRotation && (currentTime - lastHeadRotation) < 5000) {
            return PlayerAFKStateChangeEvent.AFKReason.HEAD_ROTATION;
        } else if (mostRecent == lastJump && (currentTime - lastJump) < 5000) {
            return PlayerAFKStateChangeEvent.AFKReason.JUMP_ACTIVITY;
        } else if (mostRecent == lastCommand && (currentTime - lastCommand) < 5000) {
            return PlayerAFKStateChangeEvent.AFKReason.COMMAND_ACTIVITY;
        }

        return PlayerAFKStateChangeEvent.AFKReason.MOVEMENT_DETECTED; // Default
    }

    private long getLastRecordedActivityTimestamp(Player player) {
        if (player == null) {
            return System.currentTimeMillis();
        }
        PlayerActivityData data = playerActivityData.get(player.getUniqueId());
        if (data != null && data.getLastActivityTimestamp() > 0) {
            return data.getLastActivityTimestamp();
        }
        return movementListener.getLastMovementTimestamp(player);
    }

    /**
     * Timestamp of the player's most recent tracked input.
     *
     * <p>Single source of truth for "time since last activity", shared by
     * {@link #checkWarnings(Player)} and {@link #processStagedActions(Player, long)} so warning
     * countdowns and staged action triggers can never drift apart.</p>
     */
    private long getMostRecentInputTimestamp(Player player) {
        long lastMovement = movementListener.getLastMovementTimestamp(player);
        long lastHeadRotation = movementListener.getLastHeadRotationTime(player);
        long lastJump = movementListener.getLastJumpTime(player);
        long lastCommand = movementListener.getLastCommandTime(player);

        return Math.max(Math.max(lastMovement, lastHeadRotation), Math.max(lastJump, lastCommand));
    }

    private boolean hasWindowBypass(Player player, String permission) {
        return permission != null && !permission.isEmpty() && player.hasPermission(permission);
    }

    private void sendWindowMessage(Player player, TimeWindowService.WindowEvaluation evaluation) {
        if (player == null || evaluation == null) {
            return;
        }
        String message = plugin.getConfigManager().getMessageAfkWindowActive();
        if (message == null || message.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = windowMessageCooldown.get(player.getUniqueId());
        if (last != null && (now - last) < 60000L) {
            return;
        }
        String formatted = message.replace("{time}", evaluation.nextChangeDisplay());
        player.sendMessage(adaptMsg(player, formatted));
        windowMessageCooldown.put(player.getUniqueId(), now);
    }

    private void refreshPlayerActivityData(Player player) {
        if (player == null) {
            return;
        }
        PlayerActivityData data = playerActivityData.get(player.getUniqueId());
        if (data != null) {
            data.refresh();
        }
    }

    private void recordPlayerActivity(Player player, ActivityType activityType, long timestamp) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        PlayerActivityData data = playerActivityData.computeIfAbsent(uuid, k -> new PlayerActivityData(buildActivityWeights()));
        data.recordActivity(activityType != null ? activityType : ActivityType.UNKNOWN, timestamp);
        if (plugin.getPerformanceOptimizer() != null) {
            plugin.getPerformanceOptimizer().updatePlayerActivity(player);
        }
    }

    /**
     * Builds activity weight overrides from config.
     * Only includes weights that differ from enum defaults.
     */
    private EnumMap<ActivityType, Double> buildActivityWeights() {
        EnumMap<ActivityType, Double> weights = new EnumMap<>(ActivityType.class);
        if (plugin.getConfigManager() == null) return weights;
        weights.put(ActivityType.MOVEMENT, plugin.getConfigManager().getMovementWeight());
        weights.put(ActivityType.HEAD_ROTATION, plugin.getConfigManager().getHeadRotationWeight());
        weights.put(ActivityType.JUMP, plugin.getConfigManager().getJumpWeight());
        weights.put(ActivityType.COMMAND, plugin.getConfigManager().getCommandWeight());
        return weights;
    }

    private void checkWarnings(Player player) {
        UUID uuid = player.getUniqueId();
        long currentTime = System.currentTimeMillis();
        long afkThresholdMillis = getPlayerAfkTime(player) * 1000L;

        // Find most recent activity for warning calculation
        long timeSinceActivity = currentTime - getMostRecentInputTimestamp(player);
        int secondsRemaining = Math.max(0, (int) ((afkThresholdMillis - timeSinceActivity) / 1000L));

        for (int warningTimeSeconds : plugin.getConfigManager().getAfkWarningTimes()) {
            if (secondsRemaining <= warningTimeSeconds) {
                Set<Integer> sentPlayerWarnings = warningsSent.computeIfAbsent(uuid, k -> new HashSet<>());
                if (!sentPlayerWarnings.contains(warningTimeSeconds)) {
                    boolean sent = emitAFKWarning(player, secondsRemaining, timeSinceActivity,
                            plugin.getConfigManager().getAfkWarningTimes().size(), null);
                    if (sent) {
                        sentPlayerWarnings.add(warningTimeSeconds);
                    }
                }
            }
        }
    }

    /**
     * Fires and delivers a single AFK countdown warning (event, chat message, title, log).
     *
     * <p>Shared by the global {@code afk-warnings} countdown and by per-stage
     * {@code warnings} lists so both produce identical, cancellable behavior.</p>
     *
     * @param secondsRemaining seconds left before the action fires
     * @param timeSinceActivity current idle time, reported on the event
     * @param totalWarnings    how many warnings the owning list defines
     * @param messageOverride  optional raw message from config; {@code null} uses the standard one
     * @return true when the warning was delivered, false when a listener cancelled it
     */
    private boolean emitAFKWarning(Player player, int secondsRemaining, long timeSinceActivity,
                                   int totalWarnings, String messageOverride) {
        UUID uuid = player.getUniqueId();

        PlayerAFKWarningEvent warningEvent = new PlayerAFKWarningEvent(
                player,
                secondsRemaining,
                warningCounts.getOrDefault(uuid, 0) + 1,
                totalWarnings,
                PlayerAFKWarningEvent.WarningType.STANDARD,
                timeSinceActivity,
                determineLastActivityType(player)
        );

        if (plugin.getAPI() instanceof AntiAFKPlusAPIImpl apiImpl) {
            apiImpl.handleInternalAFKWarning(warningEvent);
        }

        if (plugin.getConfigManager().isAFKWarningEventsEnabled()) {
            Bukkit.getPluginManager().callEvent(warningEvent);
        }

        if (warningEvent.isCancelled()) {
            return false;
        }

        // Priority: a listener's custom message, then the per-stage override, then the language file.
        String message;
        if (warningEvent.getCustomMessage() != null) {
            message = warningEvent.getCustomMessage();
        } else if (messageOverride != null) {
            message = ChatColor.translateAlternateColorCodes('&',
                    messageOverride.replace("{seconds}", String.valueOf(secondsRemaining)));
        } else {
            message = plugin.getConfigManager().getMessageKickWarning()
                    .replace("{seconds}", String.valueOf(secondsRemaining));
        }

        sendSafe(player, message);

        // Send title if enabled
        if (warningEvent.shouldSendTitle()) {
            String titleText = plugin.getConfigManager().getMessage(
                    "warning-title-standard", "&c⚠ AFK Warning");
            String subtitleText = plugin.getConfigManager().getMessage(
                    "warning-subtitle-standard", "&e{seconds} seconds remaining")
                    .replace("{seconds}", String.valueOf(secondsRemaining));
            player.sendTitle(titleText, subtitleText, 10, 70, 20);
        }

        AFKLogger.logAFKWarning(player, secondsRemaining);
        warningCounts.put(uuid, warningCounts.getOrDefault(uuid, 0) + 1);
        return true;
    }

    private String determineLastActivityType(Player player) {
        long lastMovement = movementListener.getLastMovementTimestamp(player);
        long lastHeadRotation = movementListener.getLastHeadRotationTime(player);
        long lastJump = movementListener.getLastJumpTime(player);
        long lastCommand = movementListener.getLastCommandTime(player);

        long mostRecent = Math.max(Math.max(lastMovement, lastHeadRotation), Math.max(lastJump, lastCommand));

        if (mostRecent == lastMovement) return "movement";
        if (mostRecent == lastHeadRotation) return "head_rotation";
        if (mostRecent == lastJump) return "jump";
        if (mostRecent == lastCommand) return "command";

        return "unknown";
    }

    /**
     * Resolves a player's AFK timeout in seconds.
     *
     * <p>{@code permission-times} entries override {@code default-afk-time}. When a
     * player matches several entries — e.g. via a wildcard permission, OP, or group
     * inheritance — the LARGEST (most permissive) value is used, deterministically.
     * Previously this iterated an unordered {@link Map} and returned the first match,
     * so a multi-rank player could randomly receive the shortest timeout.</p>
     *
     * <p>Falls back to {@code default-afk-time} only when the player matches no entry.</p>
     */
    private long getPlayerAfkTime(Player player) {
        // A WorldGuard afk-timeout region flag, when explicitly set, wins over both
        // permission-times and default-afk-time: it is the most specific, location-scoped
        // instruction the operator can give.
        Integer regionTimeout = getRegionAfkTimeout(player);
        if (regionTimeout != null && regionTimeout > 0) {
            return regionTimeout;
        }

        long bestPermissionTime = -1L;
        for (Map.Entry<String, Integer> entry : plugin.getConfigManager().getPermissionTimes().entrySet()) {
            Integer value = entry.getValue();
            if (value != null && value > 0 && player.hasPermission(entry.getKey())) {
                bestPermissionTime = Math.max(bestPermissionTime, value);
            }
        }
        return bestPermissionTime > 0 ? bestPermissionTime : plugin.getConfigManager().getDefaultAfkTime();
    }

    /**
     * Resolves the {@code afk-timeout} WorldGuard region flag for a player, memoized.
     *
     * <p>{@link #getPlayerAfkTime(Player)} is called at least twice per player per check cycle
     * (once by the main loop, once by {@link #checkWarnings(Player)}), and a region lookup is far
     * more expensive than the map scan it sits in front of. Results are therefore cached per
     * player for {@link #REGION_FLAG_CACHE_TTL_MS}, which is short enough that walking out of a
     * region is picked up on the next cycle.</p>
     *
     * @return the flag value, or {@code null} when WorldGuard is absent, the flags were never
     *         registered, or no applicable region sets the flag
     */
    private Integer getRegionAfkTimeout(Player player) {
        var wg = plugin.getWorldGuardIntegration();
        if (wg == null || !wg.areFlagsAvailable() || player == null) {
            return null;
        }

        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        CachedRegionTimeout cached = regionTimeoutCache.get(uuid);
        if (cached != null && now - cached.timestamp() < REGION_FLAG_CACHE_TTL_MS) {
            return cached.value();
        }

        Integer resolved = wg.getAfkTimeoutAt(player.getLocation());
        regionTimeoutCache.put(uuid, new CachedRegionTimeout(resolved, now));
        return resolved;
    }

    /**
     * Memoized {@code afk-timeout} region flag value. {@code value} may be {@code null}, which
     * caches the "no region sets this flag here" answer just as usefully as a hit.
     */
    private record CachedRegionTimeout(Integer value, long timestamp) { }

    /**
     * Whether the player stands in a region whose {@code afk-allowed} flag is explicitly ALLOW.
     *
     * <p>Not cached: this is only consulted once per AFK session, at the moment the final action
     * would fire, so it is not on a hot path.</p>
     */
    private boolean isAfkExplicitlyAllowedHere(Player player) {
        var wg = plugin.getWorldGuardIntegration();
        if (wg == null || !wg.areFlagsAvailable() || player == null) {
            return false;
        }
        return Boolean.TRUE.equals(wg.isAfkAllowedAt(player.getLocation()));
    }

    private void kickPlayerAfterAFK(Player player, long afkTimeMillis) {
        String detectionMethod = afkDetectionReasons.getOrDefault(player.getUniqueId(), "standard");
        int warningsSentCount = warningCounts.getOrDefault(player.getUniqueId(), 0);

        // Check if player is in an exempt world (mark as AFK but skip action)
        List<String> exemptWorlds = plugin.getConfig().getStringList("afk-action.exempt-worlds");
        if (exemptWorlds != null && !exemptWorlds.isEmpty()) {
            String currentWorld = player.getWorld().getName();
            if (exemptWorlds.contains(currentWorld)) {
                // Player is in exempt world: mark as AFK only, no teleport/kick
                forceSetManualAFKState(player, true, "exempt world");
                return;
            }
        }

        // WorldGuard 'afk-allowed' region flag set to ALLOW: the operator explicitly sanctioned
        // idling here, so mark AFK but take no further action. DENY and "unset" both fall through
        // to the normal pipeline, so this can only ever relax behavior, never tighten it.
        if (isAfkExplicitlyAllowedHere(player)) {
            forceSetManualAFKState(player, true, "afk-allowed region");
            AFKLogger.logActivity(player.getName()
                    + " is in a region with afk-allowed=ALLOW; AFK action skipped.");
            return;
        }

        // Fire kick event
        PlayerAFKKickEvent kickEvent = new PlayerAFKKickEvent(
                player,
                PlayerAFKKickEvent.KickReason.INACTIVITY_TIMEOUT,
                afkTimeMillis / 1000L,
                (System.currentTimeMillis() - movementListener.getLastMovementTimestamp(player)) / 1000L,
                detectionMethod,
                warningsSentCount,
                plugin.getConfigManager().getMessageKicked()
        );

        // --- Priority 1: Zone management override ---
        boolean zoneActionApplied = false;
        if (plugin.getConfig().getBoolean("zone-management.enabled", false)) {
            String zoneName = determinePlayerZone(player);
            if (zoneName != null && plugin.getConfig().contains("zone-management.zones." + zoneName)) {
                zoneActionApplied = applyZoneAction(kickEvent, zoneName);
            }
        }

        // --- Priority 2: Global afk-action (if no zone override applied) ---
        if (!zoneActionApplied && kickEvent.getCustomAction() == PlayerAFKKickEvent.KickAction.KICK) {
            String globalAction = plugin.getConfig().getString("afk-action.type", "KICK");
            if (globalAction != null) {
                applyGlobalAction(kickEvent, globalAction.trim().toUpperCase());
            }
        }

        // --- Priority 3: Server transfer fallback (if still default KICK) ---
        if (kickEvent.getCustomAction() == PlayerAFKKickEvent.KickAction.KICK) {
            boolean stEnabled = plugin.getConfig().getBoolean("server-transfer.enabled", false);
            String target = plugin.getConfig().getString("server-transfer.target-server", "");
            if (stEnabled && target != null && !target.trim().isEmpty()) {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.TRANSFER_SERVER);
                kickEvent.setCustomActionData(target);
            }
        }

        if (plugin.getConfigManager().isAFKKickEventsEnabled()) {
            Bukkit.getPluginManager().callEvent(kickEvent);
        }

        if (!kickEvent.isCancelled()) {
            executeKickAction(kickEvent, player, afkTimeMillis);
        }
    }

    /**
     * Applies zone-specific action override to the kick event.
     * 
     * @param kickEvent The kick event to modify
     * @param zoneName The zone name from config
     * @return true if a zone action was applied (even if it was KICK)
     */
    private boolean applyZoneAction(PlayerAFKKickEvent kickEvent, String zoneName) {
        String action = plugin.getConfig().getString("zone-management.zones." + zoneName + ".kick-action", "KICK");
        if (action == null || action.trim().isEmpty()) {
            return false;
        }

        String normalizedAction = action.trim().toUpperCase();
        switch (normalizedAction) {
            case "TELEPORT" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.TELEPORT);
                String teleportLocation = plugin.getConfig().getString(
                        "zone-management.zones." + zoneName + ".teleport-location", "");
                kickEvent.setCustomActionData(teleportLocation);
            }
            case "TRANSFER", "TRANSFER_SERVER" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.TRANSFER_SERVER);
                String transferServer = plugin.getConfig().getString(
                        "zone-management.zones." + zoneName + ".transfer-server",
                        plugin.getConfig().getString("server-transfer.target-server", ""));
                kickEvent.setCustomActionData(transferServer);
            }
            case "KICK" -> kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.KICK);
            case "MARK_AFK_ONLY", "MARK" -> kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.MARK_AFK_ONLY);
            case "GAMEMODE" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.GAMEMODE);
                String gm = plugin.getConfig().getString(
                        "zone-management.zones." + zoneName + ".gamemode", "SPECTATOR");
                kickEvent.setCustomActionData(gm);
            }
            case "COMMAND" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.COMMAND);
                String cmd = plugin.getConfig().getString(
                        "zone-management.zones." + zoneName + ".command", "");
                kickEvent.setCustomActionData(cmd);
            }
            case "NONE" -> kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.NONE);
            default -> {
                AFKLogger.logActivity("Unknown zone kick-action '" + action + "' for zone '" + zoneName + "', defaulting to KICK");
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.KICK);
            }
        }
        return true;
    }

    /**
     * Applies the global afk-action configuration to the kick event.
     * This is used when no zone-specific action is configured.
     * 
     * @param kickEvent The kick event to modify
     * @param actionType The action type string from config (already uppercased)
     */
    private void applyGlobalAction(PlayerAFKKickEvent kickEvent, String actionType) {
        switch (actionType) {
            case "TELEPORT" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.TELEPORT);
                String teleportLocation = plugin.getConfig().getString("afk-action.teleport-location", "");
                kickEvent.setCustomActionData(teleportLocation);
            }
            case "MARK_AFK_ONLY", "MARK" -> kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.MARK_AFK_ONLY);
            case "NONE" -> kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.NONE);
            case "KICK" -> { /* Already default, no change needed */ }
            case "GAMEMODE" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.GAMEMODE);
                String gm = plugin.getConfig().getString("afk-action.gamemode", "SPECTATOR");
                kickEvent.setCustomActionData(gm);
            }
            case "COMMAND" -> {
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.COMMAND);
                String cmd = plugin.getConfig().getString("afk-action.command", "");
                kickEvent.setCustomActionData(cmd);
            }
            case "TRANSFER_SERVER", "TRANSFER" -> {
                // Previously unhandled here: only zones could request a transfer, so a global
                // afk-action.type of TRANSFER_SERVER fell through to the "unknown" branch, and the
                // transfer only happened incidentally via the server-transfer fallback in
                // kickPlayerAfterAFK (and only when server-transfer.enabled was also true).
                kickEvent.setCustomAction(PlayerAFKKickEvent.KickAction.TRANSFER_SERVER);
                String target = plugin.getConfig().getString("afk-action.server",
                        plugin.getConfig().getString("server-transfer.target-server", ""));
                kickEvent.setCustomActionData(target);
            }
            default -> AFKLogger.logActivity("Unknown global afk-action type: '" + actionType + "', defaulting to KICK");
        }
    }

    // ===================================================================================
    //  Staged (incremental) AFK actions — afk-action.stages
    // ===================================================================================

    /**
     * A single entry of {@code afk-action.stages}.
     *
     * @param afterSeconds     seconds of inactivity after which this stage fires
     * @param type             action type, or {@code null} for a message/command-only stage
     * @param message          optional message sent to the player
     * @param commands         console commands to dispatch; never {@code null}
     * @param teleportLocation destination for {@code TELEPORT}
     * @param gamemode         target gamemode for {@code GAMEMODE}
     * @param server           target server for {@code TRANSFER_SERVER}
     * @param warnings         seconds-before-this-stage at which to send a countdown warning;
     *                         never {@code null}, empty means no countdown
     * @param warningMessage   optional override for the countdown message ({@code {seconds}})
     * @param permission       permission node this stage is restricted to, or {@code null} for
     *                         "applies to everyone"
     * @param permissionNegated when true the stage applies to players who do NOT have
     *                         {@code permission} (configured with a leading {@code !})
     */
    private record StagedAction(int afterSeconds, String type, String message, List<String> commands,
                                String teleportLocation, String gamemode, String server,
                                List<Integer> warnings, String warningMessage,
                                String permission, boolean permissionNegated) { }

    /**
     * Whether a stage applies to a given player.
     *
     * <p>A stage without a {@code permission} applies to everyone, which is what keeps every
     * existing configuration behaving exactly as before. With one configured, the stage is limited
     * to players holding that node — or, with a leading {@code !}, to players lacking it. This lets
     * one timeline branch by rank: give the ranks that may idle a {@code MARK_AFK_ONLY} stage and
     * send everyone else down the kick/transfer path at the same {@code after-seconds}.</p>
     */
    private boolean stageAppliesTo(Player player, StagedAction stage) {
        String permission = stage.permission();
        if (permission == null) {
            return true;
        }
        boolean has = player.hasPermission(permission);
        return stage.permissionNegated() != has;
    }

    /**
     * Parses {@code afk-action.stages} into {@link #stagedActions}.
     *
     * <p>Stages let operators build an escalating timeline — for example a warning at 5 minutes,
     * a teleport to spawn at 10, and a transfer to the lobby at 20 — which the single
     * {@code afk-action.type} could never express. When the list is absent or empty the plugin
     * keeps using {@code afk-action.type} exactly as before, so this is purely additive.</p>
     *
     * <p>Invalid entries are skipped here and reported by
     * {@code ConfigManager#validateActionStages()}; parsing never throws.</p>
     */
    private void loadStagedActions() {
        // Read once here rather than per cycle: these gate a hot-path branch.
        this.stagesIndependentTiming = plugin.getConfig()
                .getBoolean("afk-action.stage-settings.independent-timing", true);
        this.stagesKeepDefaultWarnings = plugin.getConfig()
                .getBoolean("afk-action.stage-settings.keep-default-warnings", false);

        List<StagedAction> parsed = new ArrayList<>();

        List<?> rawStages = plugin.getConfig().getList("afk-action.stages");
        if (rawStages != null) {
            for (Object raw : rawStages) {
                Map<?, ?> stage = asStageMap(raw);
                if (stage == null) {
                    continue;
                }

                // "executeAfter" is accepted as an alias to ease migration from older AFK plugins
                // that used that key name.
                Object afterRaw = stage.containsKey("after-seconds")
                        ? stage.get("after-seconds")
                        : stage.get("executeAfter");
                if (!(afterRaw instanceof Number number)) {
                    continue;
                }
                int after = number.intValue();
                if (after <= 0) {
                    continue;
                }

                String type = asTrimmedString(stage.get("type"));
                String message = asTrimmedString(stage.get("message"));
                String teleportLocation = asTrimmedString(stage.get("teleport-location"));
                String gamemode = asTrimmedString(stage.get("gamemode"));
                String server = stage.get("server") != null
                        ? asTrimmedString(stage.get("server"))
                        : asTrimmedString(stage.get("transfer-server"));

                List<String> commands = new ArrayList<>();
                String single = asTrimmedString(stage.get("command"));
                if (single != null) {
                    commands.add(single);
                }
                Object listRaw = stage.get("commands");
                if (listRaw instanceof List<?> list) {
                    for (Object entry : list) {
                        String cmd = asTrimmedString(entry);
                        if (cmd != null) {
                            commands.add(cmd);
                        }
                    }
                }

                // Per-stage countdown. Sorted descending and de-duplicated so the messages arrive
                // in the order a player expects (60 -> 30 -> 10).
                List<Integer> warnings = new ArrayList<>();
                Object warningsRaw = stage.get("warnings");
                if (warningsRaw instanceof List<?> list) {
                    for (Object entry : list) {
                        if (entry instanceof Number warnNumber) {
                            int seconds = warnNumber.intValue();
                            if (seconds > 0 && seconds < after && !warnings.contains(seconds)) {
                                warnings.add(seconds);
                            }
                        }
                    }
                }
                warnings.sort(Comparator.reverseOrder());
                String warningMessage = asTrimmedString(stage.get("warning-message"));

                // Optional permission gate. A leading '!' negates it, so "!node" targets the
                // players who lack the node. Absent key = stage applies to everyone (legacy).
                String permission = asTrimmedString(stage.get("permission"));
                boolean permissionNegated = false;
                if (permission != null && permission.startsWith("!")) {
                    permissionNegated = true;
                    permission = asTrimmedString(permission.substring(1));
                }

                if (type == null && message == null && commands.isEmpty() && warnings.isEmpty()) {
                    continue; // nothing to do
                }

                parsed.add(new StagedAction(after,
                        type != null ? type.toUpperCase() : null,
                        message,
                        List.copyOf(commands),
                        teleportLocation,
                        gamemode,
                        server,
                        List.copyOf(warnings),
                        warningMessage,
                        permission,
                        permissionNegated));
            }
        }

        // Sorted ascending so processStagedActions can stop at the first stage that is not due yet.
        parsed.sort(Comparator.comparingInt(StagedAction::afterSeconds));
        this.stagedActions = List.copyOf(parsed);

        long earliest = Long.MAX_VALUE;
        for (StagedAction stage : this.stagedActions) {
            int longestWarning = stage.warnings().isEmpty() ? 0 : stage.warnings().get(0);
            earliest = Math.min(earliest, (stage.afterSeconds() - longestWarning) * 1000L);
        }
        this.stagesEarliestTriggerMillis = earliest;

        if (!this.stagedActions.isEmpty()) {
            plugin.getLogger().info("Staged AFK actions active (" + this.stagedActions.size()
                    + " stages at " + this.stagedActions.stream().map(s -> s.afterSeconds() + "s").toList()
                    + "). The single 'afk-action.type' is not used while stages are configured.");
            plugin.getLogger().info("Stage timing: "
                    + (this.stagesIndependentTiming
                            ? "independent (measured from last activity, default-afk-time is not a gate)"
                            : "dependent (stages start only after default-afk-time flags the player AFK)")
                    + "; classic afk-warnings countdown: "
                    + (this.stagesKeepDefaultWarnings ? "kept" : "suppressed"));

            long gated = this.stagedActions.stream().filter(s -> s.permission() != null).count();
            if (gated > 0) {
                plugin.getLogger().info(gated + " of " + this.stagedActions.size()
                        + " stages are permission-gated and only run for matching players.");
            }
        }
    }

    /**
     * Normalizes a raw YAML list entry into a map.
     *
     * <p>Bukkit returns inline mappings as {@link Map} but can return
     * {@link ConfigurationSection} in some layouts; both are accepted so operators are not locked
     * into one YAML style.</p>
     */
    private Map<?, ?> asStageMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        if (raw instanceof ConfigurationSection section) {
            return section.getValues(false);
        }
        return null;
    }

    /**
     * @return the trimmed string form of a config value, or {@code null} when absent/blank
     */
    private String asTrimmedString(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Fires every staged action whose trigger time has been reached and that has not fired yet in
     * the current AFK session.
     *
     * <p>Stage timing is measured from the player's last real input, not from the moment AFK was
     * detected. That makes {@code after-seconds} absolute and intuitive ("10 minutes idle"), and it
     * matches how operators described these timelines in the plugins this feature replaces.</p>
     *
     * <p>A stage carrying a {@code permission} is only executed for players it applies to; for
     * everyone else it is consumed silently, including its countdown, so the timeline can branch by
     * rank without the other branch leaking messages.</p>
     *
     * <p>With {@code stage-settings.independent-timing} on (the default) the caller invokes this on
     * every cycle regardless of the AFK flag, so a first stage scheduled earlier than
     * {@code default-afk-time} still fires on time. With it off, the caller only invokes this once
     * the player is flagged AFK, which means every stage is effectively delayed until the AFK
     * threshold has elapsed and stages below it all fire together on that first cycle.</p>
     *
     * @param player        the player being evaluated
     * @param afkTimeMillis duration passed through to events as the AFK duration
     */
    private void processStagedActions(Player player, long afkTimeMillis) {
        if (stagedActions.isEmpty()) {
            return;
        }

        UUID uuid = player.getUniqueId();
        long inactivityMillis = System.currentTimeMillis() - getMostRecentInputTimestamp(player);

        // Self-healing reset: idle time below the earliest point at which the timeline can do
        // anything means the player has been active since it last advanced, so the session is over.
        // This does not rely on any particular activity event reaching onPlayerActivity(), which
        // matters because the pattern-enforced AFK lock can make that method return early, and
        // because with independent timing a player may run the whole timeline without ever being
        // flagged AFK. The threshold subtracts each stage's longest countdown warning, so a reset
        // can never land inside a countdown window and silence it.
        if (inactivityMillis < stagesEarliestTriggerMillis) {
            stagesExecuted.remove(uuid);
            stageWarningsSent.remove(uuid);
            return;
        }

        Set<Integer> alreadyFired = stagesExecuted.computeIfAbsent(uuid, k -> new HashSet<>());

        for (int index = 0; index < stagedActions.size(); index++) {
            StagedAction stage = stagedActions.get(index);
            long stageAtMillis = stage.afterSeconds() * 1000L;

            boolean applies = stageAppliesTo(player, stage);

            if (inactivityMillis < stageAtMillis) {
                if (!applies) {
                    // This stage will never run for this player, so it must not hold back the
                    // countdown of a later stage that does apply to them.
                    continue;
                }
                // Not due yet. Its countdown may still be running; the list is sorted, so no later
                // stage can be due either and we can stop after handling this one's warnings.
                if (!alreadyFired.contains(index)) {
                    sendStageWarnings(player, stage, index, inactivityMillis, stageAtMillis);
                }
                break;
            }
            if (!alreadyFired.add(index)) {
                continue;
            }
            if (!applies) {
                // Consumed without running: the permission gate is evaluated at the moment the
                // stage comes due, so the outcome cannot flip later in the same session.
                continue;
            }

            executeStage(player, stage, index, afkTimeMillis);

            if (!player.isOnline()) {
                // A KICK or TRANSFER_SERVER stage removed the player; later stages are moot.
                return;
            }
        }
    }

    /**
     * Sends a stage's own countdown warnings ({@code warnings: [60, 30, 10]}).
     *
     * <p>This is the stage-scoped counterpart to the global {@code afk-warnings} list. Because it
     * counts down towards the stage's own trigger time it stays correct no matter what
     * {@code default-afk-time} is set to, which the global list cannot do.</p>
     *
     * <p>Only the next pending stage's countdown runs, so two stages cannot overlap their
     * countdowns and confuse the player with two different numbers at once.</p>
     *
     * @param inactivityMillis current idle time
     * @param stageAtMillis    idle time at which the stage fires
     */
    private void sendStageWarnings(Player player, StagedAction stage, int index,
                                   long inactivityMillis, long stageAtMillis) {
        if (stage.warnings().isEmpty()) {
            return;
        }

        UUID uuid = player.getUniqueId();
        int secondsRemaining = Math.max(0, (int) ((stageAtMillis - inactivityMillis) / 1000L));
        Set<String> sent = stageWarningsSent.computeIfAbsent(uuid, k -> new HashSet<>());

        for (int warnAt : stage.warnings()) {
            if (secondsRemaining > warnAt) {
                continue;
            }
            String key = index + ":" + warnAt;
            if (!sent.add(key)) {
                continue;
            }
            emitAFKWarning(player, secondsRemaining, inactivityMillis,
                    stage.warnings().size(), stage.warningMessage());
        }
    }

    /**
     * Executes one stage: optional message, then console commands, then the typed action.
     *
     * <p>A {@link PlayerAFKKickEvent} is fired first for every stage — including message-only ones
     * — so integrations can cancel an individual stage the same way they can cancel the
     * single-action path. {@code COMMAND} stages are carried out by the command loop below rather
     * than by {@link #executeKickAction}, which is what keeps a stage from running its commands
     * twice.</p>
     */
    private void executeStage(Player player, StagedAction stage, int index, long afkTimeMillis) {
        PlayerAFKKickEvent.KickAction action = resolveStageAction(stage, index);

        PlayerAFKKickEvent kickEvent = buildStageEvent(player, stage, action, afkTimeMillis);
        if (plugin.getConfigManager().isAFKKickEventsEnabled()) {
            Bukkit.getPluginManager().callEvent(kickEvent);
        }
        if (kickEvent.isCancelled()) {
            AFKLogger.logActivity("AFK stage " + stage.afterSeconds() + "s for " + player.getName()
                    + " was cancelled by another plugin.");
            return;
        }

        if (stage.message() != null) {
            sendSafe(player, ChatColor.translateAlternateColorCodes('&', applyStagePlaceholders(stage.message(), player)));
        }

        for (String rawCommand : stage.commands()) {
            String command = applyStagePlaceholders(rawCommand, player);
            try {
                plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), command);
                AFKLogger.logActivity(player.getName() + " AFK stage " + stage.afterSeconds()
                        + "s executed command: " + command);
            } catch (Throwable t) {
                // Same hardening as the single-action path: a broken command must never propagate
                // out of the repeating AFK check task, which would freeze detection server-wide.
                plugin.getLogger().warning("[AntiAFKPlus] AFK stage command failed for "
                        + player.getName() + " ('" + command + "'): " + t.getMessage());
            }
        }

        // COMMAND was already carried out by the loop above; NONE is a deliberate no-op. Reading
        // getCustomAction() rather than the local 'action' respects any change a listener made.
        PlayerAFKKickEvent.KickAction finalAction = kickEvent.getCustomAction();
        if (finalAction != PlayerAFKKickEvent.KickAction.COMMAND
                && finalAction != PlayerAFKKickEvent.KickAction.NONE) {
            if (finalAction == PlayerAFKKickEvent.KickAction.MARK_AFK_ONLY) {
                // Recorded BEFORE the action runs, because executeKickAction routes this through
                // forceSetManualAFKState and the very next check cycle needs to know the flag came
                // from a stage, not from /afk. See the stageMarkedAfk field for why.
                stageMarkedAfk.add(player.getUniqueId());
            }
            executeKickAction(kickEvent, player, afkTimeMillis);
        }
    }

    /**
     * Builds the event object for a stage, mirroring the single-action path's context.
     */
    private PlayerAFKKickEvent buildStageEvent(Player player, StagedAction stage,
                                               PlayerAFKKickEvent.KickAction action, long afkTimeMillis) {
        String detectionMethod = afkDetectionReasons.getOrDefault(player.getUniqueId(), "standard");
        int warningsSentCount = warningCounts.getOrDefault(player.getUniqueId(), 0);

        PlayerAFKKickEvent event = new PlayerAFKKickEvent(
                player,
                PlayerAFKKickEvent.KickReason.INACTIVITY_TIMEOUT,
                afkTimeMillis / 1000L,
                (System.currentTimeMillis() - movementListener.getLastMovementTimestamp(player)) / 1000L,
                detectionMethod,
                warningsSentCount,
                plugin.getConfigManager().getMessageKicked()
        );
        event.setCustomAction(action);
        event.setCustomActionData(resolveStageActionData(stage, action));
        return event;
    }

    /**
     * Maps a stage's configured type onto a {@link PlayerAFKKickEvent.KickAction}.
     *
     * <p>Never returns {@code null}: a stage that omits {@code type} resolves to {@code COMMAND}
     * when it carries commands, otherwise to {@code NONE}. Defaulting to KICK here would turn a
     * harmless warning stage into a disconnect.</p>
     */
    private PlayerAFKKickEvent.KickAction resolveStageAction(StagedAction stage, int index) {
        String type = stage.type();
        if (type == null) {
            return stage.commands().isEmpty() ? PlayerAFKKickEvent.KickAction.NONE
                    : PlayerAFKKickEvent.KickAction.COMMAND;
        }

        return switch (type) {
            case "KICK" -> PlayerAFKKickEvent.KickAction.KICK;
            case "TELEPORT" -> PlayerAFKKickEvent.KickAction.TELEPORT;
            case "GAMEMODE" -> PlayerAFKKickEvent.KickAction.GAMEMODE;
            case "COMMAND" -> PlayerAFKKickEvent.KickAction.COMMAND;
            case "MARK_AFK_ONLY", "MARK" -> PlayerAFKKickEvent.KickAction.MARK_AFK_ONLY;
            case "TRANSFER_SERVER", "TRANSFER" -> PlayerAFKKickEvent.KickAction.TRANSFER_SERVER;
            case "NONE" -> PlayerAFKKickEvent.KickAction.NONE;
            default -> {
                AFKLogger.logActivity("Unknown afk-action.stages[" + (index + 1) + "].type '" + type
                        + "'; stage treated as NONE.");
                yield PlayerAFKKickEvent.KickAction.NONE;
            }
        };
    }

    /**
     * Picks the companion value the resolved action needs (destination, gamemode, server, ...).
     */
    private String resolveStageActionData(StagedAction stage, PlayerAFKKickEvent.KickAction action) {
        return switch (action) {
            case TELEPORT -> stage.teleportLocation() != null ? stage.teleportLocation() : "";
            case GAMEMODE -> stage.gamemode() != null ? stage.gamemode() : "SPECTATOR";
            case TRANSFER_SERVER -> stage.server() != null ? stage.server()
                    : plugin.getConfig().getString("server-transfer.target-server", "");
            case COMMAND -> stage.commands().isEmpty() ? "" : stage.commands().get(0);
            default -> "";
        };
    }

    /**
     * Substitutes the placeholders supported in stage messages and commands.
     */
    private String applyStagePlaceholders(String text, Player player) {
        return text.replace("{player}", player.getName())
                   .replace("{uuid}", player.getUniqueId().toString())
                   .replace("{world}", player.getWorld().getName());
    }

    /**
     * Executes the final action from the kick event (kick, teleport, transfer, etc.).
     * 
     * @param kickEvent The processed kick event
     * @param player The target player
     * @param afkTimeMillis How long the player has been AFK
     */
    private void executeKickAction(PlayerAFKKickEvent kickEvent, Player player, long afkTimeMillis) {
        switch (kickEvent.getCustomAction()) {
            case KICK:
                if (player.isOnline()) {
                    player.kickPlayer(kickEvent.getKickMessage());
                    AFKLogger.logAFKKick(player, afkTimeMillis / 1000L);
                }
                break;
            case MARK_AFK_ONLY:
                forceSetManualAFKState(player, true, "MARK_AFK_ONLY action");
                break;
            case TELEPORT:
                if (player.isOnline()) {
                    teleportPlayer(player, kickEvent.getCustomActionData());
                    AFKLogger.logActivity(player.getName() + " teleported instead of kicked (AFK)");
                }
                break;
            case TRANSFER_SERVER:
                if (player.isOnline()) {
                    executeServerTransfer(kickEvent, player, afkTimeMillis);
                }
                break;
            case GAMEMODE:
                if (player.isOnline()) {
                    String gmName = kickEvent.getCustomActionData();
                    if (gmName != null && !gmName.isEmpty()) {
                        try {
                            org.bukkit.GameMode gm = org.bukkit.GameMode.valueOf(gmName.toUpperCase());
                            player.setGameMode(gm);
                            AFKLogger.logActivity(player.getName() + " gamemode set to " + gm + " (AFK)");
                        } catch (IllegalArgumentException e) {
                            plugin.getLogger().warning(
                                    "Invalid gamemode '" + gmName + "' in zone AFK action for " + player.getName());
                        }
                    }
                }
                break;
            case COMMAND:
                if (player.isOnline()) {
                    String rawCmd = kickEvent.getCustomActionData();
                    if (rawCmd != null && !rawCmd.isEmpty()) {
                        String cmd = rawCmd.replace("{player}", player.getName())
                                          .replace("{uuid}", player.getUniqueId().toString());
                        try {
                            plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), cmd);
                            AFKLogger.logActivity(player.getName() + " AFK command executed: " + cmd);
                        } catch (Throwable t) {
                            // A failing AFK-action command (unknown warp, missing plugin,
                            // or the target command throwing) must not bubble up and cancel
                            // the repeating AFK check task. Log it and carry on.
                            plugin.getLogger().warning("[AntiAFKPlus] AFK-action command failed for "
                                    + player.getName() + " ('" + cmd + "'): " + t.getMessage());
                        }
                    }
                }
                break;
            case NONE:
                // Do nothing
                break;
            default:
                if (player.isOnline()) {
                    player.kickPlayer(kickEvent.getKickMessage());
                    AFKLogger.logAFKKick(player, afkTimeMillis / 1000L);
                }
                break;
        }
    }

    /**
     * Handles server transfer logic with optional countdown and pipeline support.
     */
    private void executeServerTransfer(PlayerAFKKickEvent kickEvent, Player player, long afkTimeMillis) {
        String target = kickEvent.getCustomActionData();

        Runnable doTransfer = () -> {
            boolean ok = false;
            try {
                if (plugin.getServerTransferService() != null) {
                    ok = plugin.getServerTransferService().transferPlayer(player, target);
                }
            } catch (Exception e) {
                ok = false;
            }

            if (!ok) {
                String fb = plugin.getConfig().getString("server-transfer.fallback-action", "KICK");
                if ("NONE".equalsIgnoreCase(fb)) {
                    return;
                } else if ("TELEPORT".equalsIgnoreCase(fb)) {
                    teleportPlayer(player, plugin.getConfig().getString("server-transfer.fallback-teleport-location", ""));
                } else {
                    if (player.isOnline()) {
                        player.kickPlayer(kickEvent.getKickMessage());
                        AFKLogger.logAFKKick(player, afkTimeMillis / 1000L);
                    }
                }
            }
        };

        boolean pipelineEnabled = plugin.getConfig().getBoolean("server-transfer.pipeline.enabled", false);
        java.util.List<String> steps = plugin.getConfig().getStringList("server-transfer.actions");
        boolean hasSteps = steps != null && !steps.isEmpty();
        if (pipelineEnabled && hasSteps && plugin.getActionPipelineService() != null) {
            String msg = plugin.getConfigManager().getMessage("server-transfer.transferring", "&aTransferring...");
            sendSafe(player, msg.replace("{server}", target == null ? "" : target));
            plugin.getActionPipelineService().startPipelineFromConfig(player, doTransfer);
        } else {
            boolean countdownEnabled = plugin.getConfig().getBoolean("server-transfer.countdown.enabled", false);
            int cdSeconds = Math.max(0, plugin.getConfig().getInt("server-transfer.countdown.seconds", 10));
            if (countdownEnabled && cdSeconds > 0 && plugin.getCountdownSequenceService() != null) {
                String msg = plugin.getConfigManager().getMessage("server-transfer.transferring", "&aTransferring...");
                sendSafe(player, msg.replace("{server}", target == null ? "" : target));
                plugin.getCountdownSequenceService().startServerTransferCountdown(player, doTransfer);
            } else {
                plugin.getPlatformScheduler().runTaskForEntity(player, doTransfer);
            }
        }
    }

    /**
     * Safely teleports a player to specified coordinates.
     * Format: "world,x,y,z" or "world,x,y,z,yaw,pitch"
     * 
     * @param player The player to teleport
     * @param locationString The location string from config (can be null)
     */
    private void teleportPlayer(Player player, String locationString) {
        if (player == null || !player.isOnline()) {
            AFKLogger.logActivity("Cannot teleport offline player");
            return;
        }

        String teleportMessage = plugin.getConfigManager().getMessage("kick-action-teleport",
                "&e[AntiAFK] You have been teleported due to inactivity.");

        // Use default spawn if no location specified
        if (locationString == null || locationString.trim().isEmpty()) {
            Location spawnLocation = player.getWorld().getSpawnLocation();
            player.teleport(spawnLocation);
            sendSafe(player, teleportMessage);
            AFKLogger.logActivity(player.getName() + " teleported to world spawn (AFK)");
            return;
        }

        try {
            String[] parts = locationString.split(",");
            if (parts.length < 4) {
                AFKLogger.logActivity("Invalid teleport location format: " + locationString);
                return;
            }

            String worldName = parts[0].trim();
            World world = Bukkit.getWorld(worldName);
            
            if (world == null) {
                AFKLogger.logActivity("World not found: " + worldName + ". Using current world.");
                world = player.getWorld();
            }

            double x = Double.parseDouble(parts[1].trim());
            double y = Double.parseDouble(parts[2].trim());
            double z = Double.parseDouble(parts[3].trim());

            // Optional yaw and pitch
            float yaw = 0.0f;
            float pitch = 0.0f;
            if (parts.length >= 6) {
                yaw = Float.parseFloat(parts[4].trim());
                pitch = Float.parseFloat(parts[5].trim());
            }

            Location teleportLocation = new Location(world, x, y, z, yaw, pitch);
            
            // Safety check: ensure location is safe (not in void, etc.)
            if (y < 0) {
                teleportLocation.setY(world.getSpawnLocation().getY());
            }

            player.teleport(teleportLocation);
            sendSafe(player, teleportMessage);
            AFKLogger.logActivity(player.getName() + " teleported to " + worldName + " (" + x + "," + y + "," + z + ") due to AFK");

        } catch (NumberFormatException e) {
            AFKLogger.logActivity("Invalid coordinates in teleport location: " + locationString);
            // Fallback to spawn
            Location spawnLocation = player.getWorld().getSpawnLocation();
            player.teleport(spawnLocation);
            sendSafe(player, teleportMessage);
        } catch (Exception e) {
            AFKLogger.logActivity("Error teleporting player " + player.getName() + ": " + e.getMessage());
        }
    }

    /**
     * Internal method to mark a player as AFK. Handles adding to sets and broadcasting.
     * @param player The player.
     * @param reason The reason (e.g., "auto", "manual (command)", "manual (API)").
     * @param detectionMethod The detection method for event firing.
     */
    private void markAsAFKInternal(Player player, String reason, String detectionMethod) {
        markAsAFKInternal(player, reason, detectionMethod, reason);
    }

    /**
     * @param logLabel cause shown in the console log only. {@code reason} keeps driving the AFK
     *                 type and the fired event, so changing the label never changes behavior.
     */
    private void markAsAFKInternal(Player player, String reason, String detectionMethod, String logLabel) {
        UUID uuid = player.getUniqueId();
        boolean wasAlreadyAFK = afkPlayers.contains(uuid);
        boolean wasManualAFK = manualAfkUsernames.contains(uuid);

        if (wasAlreadyAFK && !reason.contains("manual")) {
            return; // Already AFK with same type
        }

        PlayerAFKStateChangeEvent.AFKState fromState = wasManualAFK ?
                PlayerAFKStateChangeEvent.AFKState.AFK_MANUAL :
                (wasAlreadyAFK ? PlayerAFKStateChangeEvent.AFKState.AFK_AUTO : PlayerAFKStateChangeEvent.AFKState.ACTIVE);

        PlayerAFKStateChangeEvent.AFKState toState = reason.contains("manual") ?
                PlayerAFKStateChangeEvent.AFKState.AFK_MANUAL :
                PlayerAFKStateChangeEvent.AFKState.AFK_AUTO;

        PlayerAFKStateChangeEvent.AFKReason eventReason = reason.contains("manual") ?
                PlayerAFKStateChangeEvent.AFKReason.MANUAL_TOGGLE :
                PlayerAFKStateChangeEvent.AFKReason.INACTIVITY_TIMEOUT;

        // Fire state change event
        PlayerAFKStateChangeEvent stateEvent = fireAFKStateChangeEvent(player, fromState, toState,
                eventReason, detectionMethod, reason.contains("manual"));

        if (stateEvent.isCancelled()) {
            return; // Event was cancelled, don't proceed
        }

        afkPlayers.add(uuid);
        warningsSent.remove(uuid);
        sleepIgnoreHandler.update(player);

        // v3.3.2 FIX: announce only the moment the player actually becomes AFK. A player who was
        // already AFK (auto-detected, then switched to manual by MARK_AFK_ONLY, an exempt world,
        // an afk-allowed region or a refresh) used to be announced a second time.
        if (!wasAlreadyAFK) {
            String afkBroadcastMessage = plugin.getConfigManager().getMessagePlayerNowAFK()
                    .replace("{player}", player.getName());

            if(plugin.getConfigManager().shouldBroadcastAFKStateChanges()
                    && afkBroadcastMessage != null && !afkBroadcastMessage.trim().isEmpty()){
                for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                    onlinePlayer.sendMessage(afkBroadcastMessage);
                }
            }

            // /afk shows its own titles (afk-command-titles); every other cause can show these.
            if (!LOG_SOURCE_AFK_COMMAND.equals(logLabel)) {
                sendAutoAFKTitle(player);
            }
        }
        if (wasAlreadyAFK) {
            // The player was already AFK (e.g. auto-detected, then switched to manual by the AFK
            // action, an exempt world or a refresh). A second "is now AFK" line would only
            // duplicate the first one, so the change is logged in debug mode only.
            AFKLogger.logActivity(player.getName() + " AFK state updated (" + logLabel + ").");
        } else {
            AFKLogger.logAFKEnter(player, logLabel);
        }
    }

    /**
     * Shows the {@code auto-afk-title}/{@code auto-afk-subtitle} title to a player the plugin just
     * marked AFK, when {@code auto-afk-titles} is enabled. Nothing is sent when both texts are
     * blank. Runs on the player's own thread (Folia-safe) and never lets an error escape into the
     * AFK check loop.
     */
    private void sendAutoAFKTitle(Player player) {
        try {
            if (player == null || !plugin.getConfigManager().isAutoAfkTitlesEnabled()) {
                return;
            }
            String title = plugin.getConfigManager().getMessage("auto-afk-title", "&eYou are now AFK");
            String subtitle = plugin.getConfigManager().getMessage("auto-afk-subtitle", "&7Move to return");
            boolean noTitle = title == null || title.trim().isEmpty();
            boolean noSubtitle = subtitle == null || subtitle.trim().isEmpty();
            if (noTitle && noSubtitle) {
                return;
            }
            String finalTitle = noTitle ? "" : title;
            String finalSubtitle = noSubtitle ? "" : subtitle;
            plugin.getPlatformScheduler().runTaskForEntity(player, () -> {
                try {
                    if (player.isOnline()) {
                        player.sendTitle(finalTitle, finalSubtitle, 10, 70, 20);
                    }
                } catch (Exception e) {
                    AFKLogger.logActivity("Could not send AFK title to " + player.getName() + ": " + e.getMessage());
                }
            });
        } catch (Exception e) {
            AFKLogger.logActivity("Could not schedule AFK title for "
                    + (player != null ? player.getName() : "unknown") + ": " + e.getMessage());
        }
    }

    /**
     * Internal method to unmark a player from AFK. Handles removing from sets and broadcasting.
     * @param player The player.
     */
    private void unmarkAsAFKInternal(Player player) {
        UUID uuid = player.getUniqueId();
        if (!afkPlayers.remove(uuid)) {
            return; // Player was not in the general AFK set.
        }

        warningsSent.remove(uuid);
        sleepIgnoreHandler.update(player);

        // Cancelar cualquier cuenta atrás en curso (Fase 2) y pipelines (Fase 4)
        if (plugin.getCountdownSequenceService() != null) {
            plugin.getCountdownSequenceService().cancel(player);
        }
        if (plugin.getActionPipelineService() != null) {
            plugin.getActionPipelineService().cancel(player);
        }

        String notAfkBroadcastMessage = plugin.getConfigManager().getMessagePlayerNoLongerAFK()
                .replace("{player}", player.getName());

        if(plugin.getConfigManager().shouldBroadcastAFKStateChanges()
                && notAfkBroadcastMessage != null && !notAfkBroadcastMessage.trim().isEmpty()){
            for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                onlinePlayer.sendMessage(notAfkBroadcastMessage);
            }
        }
    }

    private PlayerAFKStateChangeEvent fireAFKStateChangeEvent(Player player,
                                                              PlayerAFKStateChangeEvent.AFKState fromState,
                                                              PlayerAFKStateChangeEvent.AFKState toState,
                                                              PlayerAFKStateChangeEvent.AFKReason reason,
                                                              String detectionMethod, boolean wasManual) {
        PlayerActivityData activityData = playerActivityData.get(player.getUniqueId());
        double activityScore = activityData != null ? activityData.activityScore : 0.0;

        PlayerAFKStateChangeEvent event = new PlayerAFKStateChangeEvent(
                player, fromState, toState, reason, detectionMethod, activityScore, wasManual
        );

        if (plugin.getConfigManager().isAFKStateChangeEventsEnabled()) {
            Bukkit.getPluginManager().callEvent(event);
        }
        return event;
    }

    public boolean isAFK(Player player) {
        if (player == null) return false;
        return afkPlayers.contains(player.getUniqueId());
    }

    /**
     * Checks if a player is specifically in manual AFK mode.
     * @param player The player to check.
     * @return True if the player is in manual AFK mode, false otherwise.
     */
    public boolean isManuallyAFK(Player player) {
        if (player == null) return false;
        return manualAfkUsernames.contains(player.getUniqueId());
    }

    public boolean toggleManualAFK(Player player) {
        return toggleManualAFK(player, LOG_SOURCE_API);
    }

    /**
     * Same as {@link #toggleManualAFK(Player)}. {@code logSource} only names the cause in the
     * console log (e.g. "/afk command"); it has no effect on behavior or fired events.
     */
    public boolean toggleManualAFK(Player player, String logSource) {
        UUID uuid = player.getUniqueId();
        if (manualAfkUsernames.contains(uuid)) { // Is manually AFK, turn it off
            forceSetManualAFKState(player, false, logSource);
            return false;
        } else { // Not manually AFK (or not AFK at all), turn it on
            if (isAFK(player) && !manualAfkUsernames.contains(uuid)) { // Is AFK (auto) but not manually
                sendSafe(player, plugin.getConfigManager().getMessageAlreadyAFK());
            } else if (isAFK(player)) { // Already manually AFK (should have been caught by first if, but defensive)
                sendSafe(player, plugin.getConfigManager().getMessageAlreadyAFK());
            }
            forceSetManualAFKState(player, true, logSource);
            return true;
        }
    }

    /**
     * Forces a player's manual AFK state.
     * @param player The player.
     * @param setAfk True to set as manually AFK, false to remove from AFK.
     */
    public void forceSetManualAFKState(Player player, boolean setAfk) {
        forceSetManualAFKState(player, setAfk, LOG_SOURCE_API);
    }

    /**
     * Same as {@link #forceSetManualAFKState(Player, boolean)}. {@code logSource} only names the
     * cause in the console log (e.g. "/afk command", "exempt world"); it has no effect on
     * behavior or fired events.
     */
    public void forceSetManualAFKState(Player player, boolean setAfk, String logSource) {
        applyManualAFKState(player, setAfk, logSource, true);
    }

    /**
     * @param logExit false when the caller has already logged this player's return from AFK, so
     *                the same exit is not written to the console twice.
     */
    private void applyManualAFKState(Player player, boolean setAfk, String logSource, boolean logExit) {
        UUID uuid = player.getUniqueId();

        if (setAfk) {
            boolean wasAlreadyManuallyAfk = manualAfkUsernames.contains(uuid);
            manualAfkUsernames.add(uuid);
            if (!manualAfkStartTimes.containsKey(uuid)) {
                manualAfkStartTimes.put(uuid, System.currentTimeMillis());
            }
            String logLabel = (logSource != null && !logSource.isBlank()) ? logSource : LOG_SOURCE_API;
            if (!wasAlreadyManuallyAfk) {
                manualAfkLogLabels.put(uuid, logLabel);
            }
            // The reason strings are unchanged on purpose: they decide the AFK type and the event.
            markAsAFKInternal(player, wasAlreadyManuallyAfk ? "manual (API - refresh)" : "manual (API)",
                    "api_call", logLabel);
        } else {
            String logLabel = manualAfkLogLabels.remove(uuid);
            Long manualStart = manualAfkStartTimes.get(uuid);
            boolean wasManuallyAfk = manualAfkUsernames.remove(uuid);
            // Must be cleared together with manualAfkUsernames, otherwise a stale entry here would
            // keep exempting the player from the manual-AFK branch of the check loop.
            stageMarkedAfk.remove(uuid);
            manualAfkStartTimes.remove(uuid);
            boolean wasGenerallyAfk = afkPlayers.contains(uuid);
            // v3.3.2: the player leaves AFK below (unmarkAsAFKInternal), so drop the detection
            // time too. Left behind, it went stale and made the next /afk session report the
            // time of an older AFK session.
            afkDetectionTimes.remove(uuid);
            afkDetectionReasons.remove(uuid);

            if (wasGenerallyAfk || wasManuallyAfk) {
                PlayerAFKStateChangeEvent.AFKState fromState = wasManuallyAfk ?
                        PlayerAFKStateChangeEvent.AFKState.AFK_MANUAL :
                        PlayerAFKStateChangeEvent.AFKState.AFK_AUTO;

                fireAFKStateChangeEvent(player, fromState, PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                        PlayerAFKStateChangeEvent.AFKReason.API_CALL, "api_call", false);
            }

            unmarkAsAFKInternal(player);

            // Professional fix: Clear actioned state when manually unmarked
            playersAlreadyActioned.remove(uuid);

            // v3.0.5: an explicit unmark (admin command, /afk toggle, API call)
            // is always considered an authoritative decision and clears the
            // pattern lock too.
            patternEnforcedAfk.remove(uuid);

            if (logExit) {
                if (wasManuallyAfk) {
                    long seconds = manualStart != null
                            ? Math.max(0L, (System.currentTimeMillis() - manualStart) / 1000L) : -1L;
                    AFKLogger.logAFKExit(player, logLabel != null ? logLabel : "manual", seconds);
                } else if (wasGenerallyAfk) {
                    AFKLogger.logAFKExit(player, "auto (API unmark)", -1);
                }
            }
        }
    }

    public void forceSetAutoAFKState(Player player, boolean setAfk, String detectionMethod) {
        if (player == null) {
            return;
        }

        UUID uuid = player.getUniqueId();
        String method = detectionMethod != null ? detectionMethod : "api_call";

        if (setAfk) {
            if (manualAfkUsernames.contains(uuid)) {
                forceSetManualAFKState(player, false);
            }

            boolean wasAuto = afkPlayers.contains(uuid) && !manualAfkUsernames.contains(uuid);
            if (!wasAuto) {
                markAsAFKInternal(player, "auto (API)", method);
            }

            if (afkPlayers.contains(uuid)) {
                afkDetectionTimes.put(uuid, System.currentTimeMillis());
                afkDetectionReasons.put(uuid, method);
            }
        } else {
            if (afkPlayers.contains(uuid) && !manualAfkUsernames.contains(uuid)) {
                fireAFKStateChangeEvent(player, PlayerAFKStateChangeEvent.AFKState.AFK_AUTO,
                        PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                        PlayerAFKStateChangeEvent.AFKReason.API_CALL, method, false);
                unmarkAsAFKInternal(player);
                afkDetectionTimes.remove(uuid);
                afkDetectionReasons.remove(uuid);
                playersAlreadyActioned.remove(uuid);
                // An explicit unmark is authoritative, same as forceSetActive().
                patternEnforcedAfk.remove(uuid);
            }
        }
    }

    public void forceSetActive(Player player, PlayerAFKStateChangeEvent.AFKReason reason, String detectionMethod) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        PlayerAFKStateChangeEvent.AFKReason finalReason = reason != null ? reason : PlayerAFKStateChangeEvent.AFKReason.API_CALL;
        String method = detectionMethod != null ? detectionMethod : "api_call";

        // v3.0.5: an explicit "make active" call (admin command, API,
        // duration-expired etc.) is authoritative and clears the pattern lock.
        patternEnforcedAfk.remove(uuid);

        if (manualAfkUsernames.contains(uuid)) {
            forceSetManualAFKState(player, false);
        }

        if (afkPlayers.contains(uuid) && !manualAfkUsernames.contains(uuid)) {
            fireAFKStateChangeEvent(player, PlayerAFKStateChangeEvent.AFKState.AFK_AUTO,
                    PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                    finalReason, method, false);
            unmarkAsAFKInternal(player);
            afkDetectionTimes.remove(uuid);
            afkDetectionReasons.remove(uuid);
            playersAlreadyActioned.remove(uuid);
        }
    }

    public boolean isAutoAFK(Player player) {
        if (player == null) return false;
        UUID uuid = player.getUniqueId();
        return afkPlayers.contains(uuid) && !manualAfkUsernames.contains(uuid);
    }

    public Long getManualAFKStartTime(Player player) {
        if (player == null) return null;
        return manualAfkStartTimes.get(player.getUniqueId());
    }

    public Set<UUID> getAfkPlayerUUIDs() {
        return new HashSet<>(afkPlayers);
    }

    public Map<UUID, Long> getAfkDetectionTimesSnapshot() {
        return new HashMap<>(afkDetectionTimes);
    }

    public Map<UUID, String> getAfkDetectionReasonsSnapshot() {
        return new HashMap<>(afkDetectionReasons);
    }

    public Map<UUID, Long> getManualAfkStartTimesSnapshot() {
        return new HashMap<>(manualAfkStartTimes);
    }

    public void onPlayerActivity(Player player) {
        onPlayerActivity(player, ActivityType.UNKNOWN);
    }

    public void onPlayerActivity(Player player, ActivityType activityType) {
        if (player == null) {
            return;
        }

        UUID uuid = player.getUniqueId();
        boolean wasManuallyAfk = manualAfkUsernames.contains(uuid);
        ActivityType type = activityType != null ? activityType : ActivityType.UNKNOWN;

        // v3.0.5: If the player was forced AFK by the PatternDetector, only a
        // strong input signal can release them. A bare PlayerMoveEvent or a
        // passive interact is not enough — those are exactly the signals that
        // AFK pools, hold-spacebar setups and similar bypasses produce
        // without real player presence. Strong signals come from inputs that
        // a script or a stuck key cannot reasonably fake on their own:
        // chat messages, executed commands, inventory clicks, fishing rod
        // success, sprint/sneak toggles and explicit camera rotation.
        if (patternEnforcedAfk.contains(uuid) && !isStrongActivity(type)) {
            return;
        }

        if (wasManuallyAfk) {
            forceSetManualAFKState(player, false);
        } else if (afkPlayers.contains(uuid)) {
            // Auto-detected AFK: unmark immediately so the "no longer AFK"
            // broadcast fires at the moment of activity instead of waiting for
            // the next check cycle (up to afk-check-interval-seconds later).
            // Without this, the broadcast only arrives after the next timer tick —
            // and if the kick fires in that same tick, it never arrives at all.
            long afkDuration = System.currentTimeMillis() - afkDetectionTimes.getOrDefault(uuid, System.currentTimeMillis());
            String detectionMethod = afkDetectionReasons.getOrDefault(uuid, "auto_detection");
            fireAFKStateChangeEvent(player, PlayerAFKStateChangeEvent.AFKState.AFK_AUTO,
                    PlayerAFKStateChangeEvent.AFKState.ACTIVE,
                    determineActivityReason(player), detectionMethod, false);
            AFKLogger.logAFKExit(player, "auto (activity detected)", afkDuration / 1000L);
            unmarkAsAFKInternal(player);
            afkDetectionTimes.remove(uuid);
            afkDetectionReasons.remove(uuid);
            warningCounts.remove(uuid);
        }

        // Strong activity also lifts the pattern lock so future movement
        // is treated normally.
        patternEnforcedAfk.remove(uuid);

        // Professional fix: Clear actioned state when player shows activity
        playersAlreadyActioned.remove(uuid);

        // Real activity ends the AFK session, so the staged action timeline restarts from zero
        // the next time the player goes AFK.
        stagesExecuted.remove(uuid);
        stageWarningsSent.remove(uuid);

        // Update activity tracking
        recordPlayerActivity(player, type, System.currentTimeMillis());

        if (plugin.getAPI() instanceof AntiAFKPlusAPIImpl apiImpl) {
            apiImpl.handleInternalActivity(player, type);
        }
    }

    /**
     * v3.0.5: Returns whether an activity type is a strong human-input signal,
     * i.e. one that cannot reasonably be reproduced by passive sources like
     * water current, slime bouncing, piston push or a held key. These are
     * the signals allowed to lift the pattern-enforced AFK lock.
     *
     * Notes on what is intentionally NOT strong:
     *  - MOVEMENT: triggered by water push, falling, pistons, etc.
     *  - JUMP: spacebar can be held (Quazar's report explicitly mentions this).
     *  - INTERACTION: covered by the toggle "Use Item" bypass, can repeat.
     *  - BLOCK_BREAK: an auto-clicker can hold left click.
     *  - CUSTOM: used by the keystroke detector itself.
     *
     * HEAD_ROTATION is strong because the existing rotation threshold (5°)
     * is already well above any passive source — only mouse input can reach it.
     */
    private boolean isStrongActivity(ActivityType type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case CHAT:
            case COMMAND:
            case INVENTORY:
            case FISHING:
            case HEAD_ROTATION:
                return true;
            default:
                return false;
        }
    }

    public void recordCustomActivity(Player player, ActivityType activityType) {
        if (player == null || activityType == null) {
            return;
        }
        recordPlayerActivity(player, activityType, System.currentTimeMillis());
    }

    public void clearPlayerData(Player player) {
        UUID uuid = player.getUniqueId();
        afkPlayers.remove(uuid);
        sleepIgnoreHandler.release(player);
        manualAfkUsernames.remove(uuid);
        stageMarkedAfk.remove(uuid);
        manualAfkStartTimes.remove(uuid);
        manualAfkLogLabels.remove(uuid);
        warningsSent.remove(uuid);
        afkDetectionTimes.remove(uuid);
        afkDetectionReasons.remove(uuid);
        playerActivityData.remove(uuid);
        warningCounts.remove(uuid);
        windowMessageCooldown.remove(uuid);
        
        // Professional fix: Clear actioned state when player data is cleared
        playersAlreadyActioned.remove(uuid);

        // Staged-action bookkeeping and region flag memo are per-session; drop them with the rest
        // so none of these maps can grow unbounded across reconnects.
        stagesExecuted.remove(uuid);
        stageWarningsSent.remove(uuid);
        regionTimeoutCache.remove(uuid);

        // v3.0.5: clear the pattern-enforced AFK lock
        patternEnforcedAfk.remove(uuid);

        // Clear pattern detector data
        if (patternDetector != null) {
            patternDetector.clearPlayerData(player);
        }

        AFKLogger.logActivity(player.getName() + "'s AFK data cleared.");
    }

    public long getLastMovementTimestampForPlayer(Player player) {
        if (player == null || movementListener == null) return System.currentTimeMillis();
        return movementListener.getLastMovementTimestamp(player);
    }

    // Enhanced getters for v2.0

    public String getAFKDetectionReason(Player player) {
        return afkDetectionReasons.get(player.getUniqueId());
    }

    public long getAFKDetectionTime(Player player) {
        return afkDetectionTimes.getOrDefault(player.getUniqueId(), 0L);
    }

    /**
     * When the player's current AFK period started, whatever put them there: automatic detection,
     * {@code /afk}, an AFK action or the API. Uses the earliest known start when both are recorded
     * (e.g. auto-detected, then switched to manual by {@code MARK_AFK_ONLY}).
     *
     * @return epoch millis, or 0 when the player is not AFK or no start time is known
     */
    public long getAFKStartTime(Player player) {
        if (player == null) {
            return 0L;
        }
        UUID uuid = player.getUniqueId();
        if (!afkPlayers.contains(uuid)) {
            return 0L;
        }
        long detected = afkDetectionTimes.getOrDefault(uuid, 0L);
        Long manual = manualAfkStartTimes.get(uuid);
        long manualStart = manual != null ? manual : 0L;
        if (detected > 0L && manualStart > 0L) {
            return Math.min(detected, manualStart);
        }
        return Math.max(detected, manualStart);
    }

    public PlayerActivityData getPlayerActivityData(Player player) {
        return playerActivityData.get(player.getUniqueId());
    }

    public PatternDetector getPatternDetector() {
        return patternDetector;
    }

    /**
     * PROFESSIONAL FIX: Public method to execute AFK action (kick/teleport) from external sources.
     * This allows PatternDetector to properly execute configured actions instead of just marking AFK.
     *
     * @param player The player to apply the action to
     * @param detectionReason The reason for triggering the action (e.g., "pattern_violation")
     */
    public void executeAFKAction(Player player, String detectionReason) {
        if (player == null || !player.isOnline()) return;

        UUID uuid = player.getUniqueId();

        // v3.0.5: Lock the AFK state behind the strong-input requirement so that
        // passive movement (water push, hold-spacebar, piston, falling, etc.)
        // cannot immediately revert it.
        patternEnforcedAfk.add(uuid);

        // Mark as AFK first
        if (!afkPlayers.contains(uuid)) {
            markAsAFKInternal(player, "auto (" + detectionReason + ")", detectionReason);
            afkDetectionTimes.put(uuid, System.currentTimeMillis());
            afkDetectionReasons.put(uuid, detectionReason);
        }

        // v3.3: players allowed to idle in AFK pools are only flagged, never actioned. The lock
        // above still applies, so the pool cannot flip them back to "active". playersAlreadyActioned
        // is left untouched on purpose: no action ran, so the regular idle-time flow stays intact
        // for them once they leave the pool.
        if (isPatternMarkOnly(player)) {
            AFKLogger.logActivity(player.getName() + " triggered " + detectionReason
                    + " but has " + PATTERN_MARK_ONLY_PERMISSION + "; marked AFK only.");
            return;
        }

        // Execute the configured action (kick/teleport/etc.) only once
        if (!playersAlreadyActioned.contains(uuid)) {
            long timeSinceDetection = System.currentTimeMillis() - afkDetectionTimes.getOrDefault(uuid, System.currentTimeMillis());

            if (!stagedActions.isEmpty()) {
                // With a staged timeline configured, 'afk-action.type' is unused, so falling back to
                // it here would silently do the wrong thing. A confirmed bot/pattern violation
                // warrants the operator's terminal action, so jump straight to the last stage that
                // applies to this player and mark the whole timeline as spent for this session.
                int finalIndex = -1;
                for (int i = stagedActions.size() - 1; i >= 0; i--) {
                    if (stageAppliesTo(player, stagedActions.get(i))) {
                        finalIndex = i;
                        break;
                    }
                }

                Set<Integer> fired = stagesExecuted.computeIfAbsent(uuid, k -> new HashSet<>());
                for (int i = 0; i < stagedActions.size(); i++) {
                    fired.add(i);
                }

                if (finalIndex >= 0) {
                    executeStage(player, stagedActions.get(finalIndex), finalIndex, timeSinceDetection);
                } else {
                    // Every stage is permission-gated away from this player. Marking AFK (done
                    // above) is the only thing the operator's configuration sanctions, so stop
                    // here rather than inventing a kick they never asked for.
                    AFKLogger.logActivity(player.getName() + " triggered " + detectionReason
                            + " but no staged action applies to them; marked AFK only.");
                }
            } else {
                kickPlayerAfterAFK(player, timeSinceDetection);
            }

            playersAlreadyActioned.add(uuid);
        }
    }

    /**
     * v3.3: Whether pattern detection should only flag this player as AFK instead of running the
     * configured AFK action. Intended for ranks that are allowed to idle in AFK pools.
     * Must be called from the player's entity/main thread (permission check).
     */
    public boolean isPatternMarkOnly(Player player) {
        return player != null && player.hasPermission(PATTERN_MARK_ONLY_PERMISSION);
    }

    /**
     * v3.3: Whether the player is currently AFK because of pattern detection and still held there
     * by the pattern lock (only strong input releases it). Such players need no further analysis.
     */
    public boolean isPatternLocked(Player player) {
        if (player == null) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        return patternEnforcedAfk.contains(uuid) && afkPlayers.contains(uuid);
    }

    public void shutdown() {
        plugin.getLogger().info("Shutting down Enhanced AFKManager v2.0...");

        sleepIgnoreHandler.shutdown();

        if (this.afkCheckTask != null && !this.afkCheckTask.isCancelled()) {
            this.afkCheckTask.cancel();
            this.afkCheckTask = null;
            plugin.getLogger().info("AFK check task successfully cancelled.");
        }

        if (this.patternDetector != null) {
            this.patternDetector.shutdown();
        }

        plugin.getLogger().info("Enhanced AFKManager v2.0 shutdown complete.");
    }

    /**
     * Determines which AFK zone the player is currently in.
     * 
     * With WorldGuard: Uses region-based detection to match player location to a zone.
     * Without WorldGuard: Returns the first configured zone as a global fallback,
     * allowing zone-management to work without WorldGuard for simple setups.
     */
    private String determinePlayerZone(Player player) {
        // Prefer WorldGuard integration when available
        var wg = plugin.getWorldGuardIntegration();
        boolean requireWorldGuard = plugin.getConfig().getBoolean("zone-management.require-worldguard", false);

        if (wg != null && wg.isAvailable() && plugin.getConfig().getBoolean("zone-management.enabled", false)) {
            String z = wg.determineZoneAt(player != null ? player.getLocation() : null);
            if (z != null) return z;
        }

        // If WorldGuard is required but not available/didn't match, don't fallback
        if (requireWorldGuard) {
            return null;
        }

        // Fallback without WorldGuard: return the first configured zone that exists.
        //
        // This is a genuine global fallback, NOT location-aware: every player is matched to the
        // same zone no matter where they stand. That is intentional for single-zone setups, but it
        // silently ignores every other configured zone, which looks like "zones are broken" to
        // operators who defined several. Warn once so the behavior is discoverable.
        var zonesSection = plugin.getConfig().getConfigurationSection("zone-management.zones");
        if (zonesSection != null) {
            var zoneNames = zonesSection.getKeys(false);
            if (!zoneNames.isEmpty()) {
                String first = zoneNames.iterator().next();
                if (!zoneFallbackWarningLogged) {
                    zoneFallbackWarningLogged = true;
                    if (zoneNames.size() > 1) {
                        plugin.getLogger().warning("zone-management is enabled with " + zoneNames.size()
                                + " zones but WorldGuard region matching is unavailable, so ALL players are "
                                + "being matched to the first zone ('" + first + "'). The remaining zones "
                                + zoneNames.stream().skip(1).toList() + " are ignored. Install WorldGuard and "
                                + "enable 'integrations.worldguard.enabled' for per-region zones.");
                    } else {
                        plugin.getLogger().info("zone-management: applying single zone '" + first
                                + "' globally (no WorldGuard region matching in use).");
                    }
                }
                return first;
            }
        }
        return null;
    }

    // Inner class for enhanced activity tracking
    public static class PlayerActivityData {
        private final Deque<ActivityEntry> activityHistory = new ArrayDeque<>();
        private final EnumMap<ActivityType, Long> lastActivityTimes = new EnumMap<>(ActivityType.class);
        private final EnumMap<ActivityType, Double> configWeights;
        private long lastActivityTimestamp = 0L;
        private ActivityType lastActivityType = ActivityType.UNKNOWN;
        private double activityScore = 0.0;

        /**
         * Creates PlayerActivityData with custom activity weights from config.
         * @param configWeights weight overrides from config; null or empty falls back to enum defaults
         */
        public PlayerActivityData(EnumMap<ActivityType, Double> configWeights) {
            this.configWeights = configWeights != null ? configWeights : new EnumMap<>(ActivityType.class);
        }

        /** Creates PlayerActivityData with default enum weights. */
        public PlayerActivityData() {
            this(null);
        }

        public synchronized void recordActivity(ActivityType type, long timestamp) {
            activityHistory.addLast(new ActivityEntry(type, timestamp));
            while (activityHistory.size() > MAX_STORED_ACTIVITIES) {
                activityHistory.removeFirst();
            }
            lastActivityTimes.put(type, timestamp);
            lastActivityTimestamp = timestamp;
            lastActivityType = type;
            trimHistory(timestamp);
            recalculateScore(timestamp);
        }

        public synchronized void refresh() {
            long now = System.currentTimeMillis();
            trimHistory(now);
            recalculateScore(now);
        }

        private void trimHistory(long currentTime) {
            while (!activityHistory.isEmpty() &&
                    currentTime - activityHistory.peekFirst().timestamp > ACTIVITY_HISTORY_WINDOW_MS) {
                activityHistory.removeFirst();
            }
        }

        private void recalculateScore(long currentTime) {
            double score = 0.0;
            for (ActivityEntry entry : activityHistory) {
                if (currentTime - entry.timestamp <= ACTIVITY_SCORE_WINDOW_MS) {
                    // Use config weight if available, otherwise fall back to enum default
                    double weight = configWeights.getOrDefault(entry.type, entry.type.getActivityWeight());
                    score += weight;
                }
            }
            activityScore = Math.min(100.0, score * 5.0); // Normalize to 0-100 range
        }

        public synchronized Map<ActivityType, Integer> getActivityCounts(long windowMs) {
            long cutoff = System.currentTimeMillis() - windowMs;
            EnumMap<ActivityType, Integer> counts = new EnumMap<>(ActivityType.class);
            for (ActivityEntry entry : activityHistory) {
                if (entry.timestamp >= cutoff) {
                    counts.merge(entry.type, 1, Integer::sum);
                }
            }
            return counts;
        }

        public synchronized Map<ActivityType, Long> getLastActivityTimes() {
            return new EnumMap<>(lastActivityTimes);
        }

        public synchronized int getTotalActivities(long windowMs) {
            long cutoff = System.currentTimeMillis() - windowMs;
            int total = 0;
            for (ActivityEntry entry : activityHistory) {
                if (entry.timestamp >= cutoff) {
                    total++;
                }
            }
            return total;
        }

        public synchronized double getActivityScore() {
            return activityScore;
        }

        public synchronized long getLastActivityTimestamp() {
            return lastActivityTimestamp;
        }

        public synchronized ActivityType getLastActivityType() {
            return lastActivityType;
        }

        public synchronized boolean isHighActivity() {
            return activityScore >= 50.0;
        }

        public synchronized boolean isLowActivity() {
            return activityScore <= 10.0;
        }

        private static class ActivityEntry {
            private final ActivityType type;
            private final long timestamp;

            private ActivityEntry(ActivityType type, long timestamp) {
                this.type = type;
                this.timestamp = timestamp;
            }
        }
    }
}
