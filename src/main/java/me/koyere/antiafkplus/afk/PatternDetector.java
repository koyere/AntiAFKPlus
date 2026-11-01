// PatternDetector.java - NEW v2.0 - Smart AFK Pool Detection
package me.koyere.antiafkplus.afk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.entity.Player;

import me.koyere.antiafkplus.AntiAFKPlus;
import me.koyere.antiafkplus.events.PlayerAFKPatternDetectedEvent;
import me.koyere.antiafkplus.platform.PlatformScheduler;
import me.koyere.antiafkplus.utils.AFKLogger;

/**
 * Detects suspicious movement patterns that indicate AFK machines or pools.
 * Analyzes player movement history to identify repetitive or confined movement
 * patterns.
 *
 * THREAD-SAFETY (v2.8):
 * - Pattern analysis runs asynchronously (runTaskTimerAsync) for performance
 * - Event firing and post-processing happens synchronously on main thread
 * (runTaskForEntity)
 * - All data structures use ConcurrentHashMap/ConcurrentLinkedDeque for
 * thread-safe access
 * - This ensures Paper 1.21.8 compatibility and prevents IllegalStateException
 */
public class PatternDetector {

    /**
     * Immutable snapshot of a player's state captured on the main thread before
     * async analysis begins. Carries all Bukkit API values needed by the analyzer
     * so the async phase never needs to call Bukkit directly.
     */
    private record PlayerAnalysisSnapshot(
            Player player,              // opaque scheduling handle — only passed to runTaskForEntity, never read
            UUID uuid,
            String playerName,
            boolean inWater,
            long lastKeystrokeTime,     // pre-fetched on main thread
            long keystrokeTimeoutMs,    // pre-fetched on main thread
            long lastCommandTime,       // pre-fetched on main thread
            long lastHeadRotationTime,  // pre-fetched on main thread
            long lastJumpTime,          // pre-fetched on main thread
            long lastAnyInteractTime,   // pre-fetched on main thread — set even for passive (filtered) events
            MovementListener.PlayerLocationData locationData) {}

    private final AntiAFKPlus plugin;
    private final MovementListener movementListener;
    private final AFKManager afkManager;

    // Default pattern detection configuration (overridden by config)
    // v2.9.4: Updated defaults to reduce false positives
    private static final double DEFAULT_WATER_CIRCLE_RADIUS = 4.0;
    private static final int DEFAULT_MIN_SAMPLES_FOR_PATTERN = 40;
    private static final double DEFAULT_CONFINED_SPACE_THRESHOLD = 12.0;
    private static final long DEFAULT_PATTERN_ANALYSIS_INTERVAL_MS = 30000;
    private static final double DEFAULT_REPETITIVE_MOVEMENT_THRESHOLD = 0.95;
    private static final int DEFAULT_MAX_PATTERN_VIOLATIONS = 8;
    private static final double DEFAULT_LARGE_POOL_THRESHOLD = 25.0;
    private static final int DEFAULT_MIN_SAMPLES_FOR_LARGE_POOL = 30;
    private static final long MINIMUM_ANALYSIS_INTERVAL_TICKS = 20L; // 1s safety floor

    // v2.9.4 NEW: Constants for linear movement detection and activity grace period
    private static final long DEFAULT_ACTIVITY_GRACE_PERIOD_MS = 60000; // 1 minute grace after active gameplay
    private static final double DEFAULT_LINEAR_MOVEMENT_THRESHOLD = 0.3; // Max direction variance for linear movement
    private static final double DEFAULT_MIN_DIRECTION_VARIANCE = 0.15; // Min variance required for repetitive detection

    // Player pattern tracking (thread-safe for concurrent access)
    private final Map<UUID, PatternData> playerPatterns = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Integer> patternViolations = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Deque<DetectedPatternRecord>> recentDetections = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_STORED_PATTERN_DETECTIONS = 64;

    private PlatformScheduler.ScheduledTask analysisTask;

    // Configurable values (loaded from ConfigManager)
    private double waterCircleRadius;
    private int minSamplesForPattern;
    private double confinedSpaceThreshold;
    private long patternAnalysisIntervalMs;
    private double repetitiveMovementThreshold;
    private int maxPatternViolations;
    private double largePoolThreshold;
    private int minSamplesForLargePool;
    private boolean largePoolDetectionEnabled;
    private boolean keystrokeTimeoutDetectionEnabled;

    // v2.9.4 NEW: Configurable values for false positive reduction
    private long activityGracePeriodMs;
    private double linearMovementThreshold;
    private double minDirectionVariance;
    private boolean linearMovementExclusionEnabled;

    public PatternDetector(AntiAFKPlus plugin, MovementListener movementListener, AFKManager afkManager) {
        this.plugin = plugin;
        this.movementListener = movementListener;
        this.afkManager = afkManager;
        loadConfigValues();
        restartPatternAnalysis();
    }

    public void reloadFromConfig() {
        loadConfigValues();
        restartPatternAnalysis();
    }

    private void loadConfigValues() {
        if (plugin.getConfigManager() == null) {
            // Fallback to defaults if config manager is unavailable
            this.waterCircleRadius = DEFAULT_WATER_CIRCLE_RADIUS;
            this.minSamplesForPattern = DEFAULT_MIN_SAMPLES_FOR_PATTERN;
            this.confinedSpaceThreshold = DEFAULT_CONFINED_SPACE_THRESHOLD;
            this.patternAnalysisIntervalMs = DEFAULT_PATTERN_ANALYSIS_INTERVAL_MS;
            this.repetitiveMovementThreshold = DEFAULT_REPETITIVE_MOVEMENT_THRESHOLD;
            this.maxPatternViolations = DEFAULT_MAX_PATTERN_VIOLATIONS;
            this.largePoolThreshold = DEFAULT_LARGE_POOL_THRESHOLD;
            this.minSamplesForLargePool = DEFAULT_MIN_SAMPLES_FOR_LARGE_POOL;
            this.largePoolDetectionEnabled = true;
            this.keystrokeTimeoutDetectionEnabled = true;
            // v2.9.4 defaults
            this.activityGracePeriodMs = DEFAULT_ACTIVITY_GRACE_PERIOD_MS;
            this.linearMovementThreshold = DEFAULT_LINEAR_MOVEMENT_THRESHOLD;
            this.minDirectionVariance = DEFAULT_MIN_DIRECTION_VARIANCE;
            this.linearMovementExclusionEnabled = true;
            return;
        }

        this.waterCircleRadius = plugin.getConfigManager().getWaterCircleRadius();
        this.minSamplesForPattern = plugin.getConfigManager().getMinSamplesForPattern();
        this.confinedSpaceThreshold = plugin.getConfigManager().getConfinedSpaceThreshold();
        this.patternAnalysisIntervalMs = plugin.getConfigManager().getPatternAnalysisInterval();
        this.repetitiveMovementThreshold = plugin.getConfigManager().getRepetitiveMovementThreshold();
        this.maxPatternViolations = plugin.getConfigManager().getMaxPatternViolations();
        this.largePoolThreshold = plugin.getConfigManager().getLargePoolThreshold();
        this.minSamplesForLargePool = plugin.getConfigManager().getMinSamplesForLargePool();
        this.largePoolDetectionEnabled = plugin.getConfigManager().isLargePoolDetectionEnabled();
        this.keystrokeTimeoutDetectionEnabled = plugin.getConfigManager().isKeystrokeTimeoutDetectionEnabled();

        // v2.9.4 NEW: Load false positive reduction settings
        this.activityGracePeriodMs = plugin.getConfigManager().getActivityGracePeriodMs();
        this.linearMovementThreshold = plugin.getConfigManager().getLinearMovementThreshold();
        this.minDirectionVariance = plugin.getConfigManager().getMinDirectionVariance();
        this.linearMovementExclusionEnabled = plugin.getConfigManager().isLinearMovementExclusionEnabled();
    }

    private void restartPatternAnalysis() {
        if (this.analysisTask != null && !this.analysisTask.isCancelled()) {
            this.analysisTask.cancel();
        }
        if (!isPatternDetectionGloballyEnabled()) {
            return;
        }
        Runnable analysisBody = this::analyzeAllPlayerPatterns;
        long intervalTicks = Math.max(MINIMUM_ANALYSIS_INTERVAL_TICKS, patternAnalysisIntervalMs / 50L);
        this.analysisTask = plugin.getPlatformScheduler()
                .runTaskTimerAsync(analysisBody, intervalTicks, intervalTicks);
    }

    private boolean isPatternDetectionGloballyEnabled() {
        if (plugin.getConfigManager() == null) {
            return false;
        }
        return plugin.getConfigManager().isPatternDetectionModuleEnabled();
    }

    private void analyzeAllPlayerPatterns() {
        if (!isPatternDetectionGloballyEnabled()) {
            return;
        }
        // Step 1 — collect player snapshots on the main thread.
        // All Bukkit API calls (getOnlinePlayers, hasPermission, getWorld, isInWater)
        // must happen here; the async analysis phase below uses only the snapshot.
        plugin.getPlatformScheduler().runTask(() -> {
            if (!isPatternDetectionGloballyEnabled()) return;

            List<String> disabledWorlds = plugin.getConfigManager().getDisabledWorlds();
            List<String> enabledWorlds = plugin.getConfigManager().getEnabledWorlds();

            List<PlayerAnalysisSnapshot> snapshots = new ArrayList<>();
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                if (player.hasPermission("antiafkplus.bypass")) continue;
                // v3.3: this node was declared in plugin.yml but never checked anywhere.
                if (player.hasPermission("antiafkplus.bypass.patterns")) continue;
                // v3.3: already AFK through pattern detection and locked there. Re-analyzing would
                // only repeat detection events and admin alerts every cycle (e.g. a mark-only
                // player sitting in an AFK pool). Analysis resumes once real input lifts the lock.
                if (afkManager.isPatternLocked(player)) continue;

                String worldName = player.getWorld().getName();
                if (disabledWorlds.contains(worldName)) continue;
                if (!enabledWorlds.isEmpty() && !enabledWorlds.contains(worldName)) continue;

                MovementListener.PlayerLocationData locationData = movementListener.getPlayerLocationData(player);
                if (locationData == null || locationData.locationHistory.size() < minSamplesForPattern) continue;

                snapshots.add(new PlayerAnalysisSnapshot(
                        player,
                        player.getUniqueId(),
                        player.getName(),
                        player.isInWater(),
                        movementListener.getLastKeystrokeTime(player),
                        movementListener.getKeystrokeTimeoutMs(),
                        movementListener.getLastCommandTime(player),
                        movementListener.getLastHeadRotationTime(player),
                        movementListener.getLastJumpTime(player),
                        movementListener.getLastAnyInteractTime(player),
                        locationData));
            }

            if (snapshots.isEmpty()) return;

            // Step 2 — run CPU-bound analysis async. The snapshot carries every value
            // the analyzer needs; no Bukkit API calls happen inside this phase.
            // handleSuspiciousPattern schedules player-affecting actions back to the
            // main/entity thread via runTaskForEntity.
            plugin.getPlatformScheduler().runTaskAsync(() -> {
                for (PlayerAnalysisSnapshot snap : snapshots) {
                    analyzePlayerPattern(snap);
                }
            });
        });
    }

    private void analyzePlayerPattern(PlayerAnalysisSnapshot snap) {
        // Extract snapshot values — no Bukkit API calls below this point.
        UUID uuid = snap.uuid();
        MovementListener.PlayerLocationData locationData = snap.locationData();

        PatternData patternData = playerPatterns.computeIfAbsent(uuid, k -> new PatternData());

        // Take a consistent snapshot of the CopyOnWriteArrayList before analysis.
        List<MovementListener.LocationSnapshot> history = new java.util.ArrayList<>(locationData.locationHistory);
        if (history.size() < minSamplesForPattern)
            return;

        // Lightweight activity gate: skip only when the player has done absolutely
        // nothing since the last analysis cycle — no movement, no interact event,
        // no command. The original gate used locationData.lastUpdate alone, which
        // only advances on PlayerMoveEvent. A stationary AFK miner (cobble gen,
        // bedrock, etc.) never moves, so that gate permanently suppressed detection
        // after the first cycle. We now also fold in lastAnyInteractTime (recorded
        // before the passive filter fires) so a cobble-gen miner whose client keeps
        // sending LEFT_CLICK_BLOCK is never skipped, even though those clicks are
        // all passive and do not update locationData.lastUpdate.
        long lastActivity = Math.max(locationData.lastUpdate,
                Math.max(snap.lastAnyInteractTime(), snap.lastCommandTime()));
        if (lastActivity > 0 && lastActivity <= patternData.lastAnalysis) {
            return;
        }

        // v2.9.4: Skip if the player has recent active gameplay (grace period).
        // shouldSkipDueToRecentActivity reads only ConcurrentHashMap timestamps — safe from async.
        if (shouldSkipDueToRecentActivity(snap)) {
            if (plugin.getConfigManager().isDebugEnabled()) {
                plugin.getLogger().info("[PatternDetector] Skipping " + snap.playerName() +
                        " - recent activity grace period active");
            }
            patternViolations.computeIfPresent(uuid, (k, v) -> Math.max(0, v - 2));
            patternData.lastAnalysis = System.currentTimeMillis();
            return;
        }

        // Get recent movement history (last N positions)
        List<MovementListener.LocationSnapshot> recentHistory = history.subList(
                Math.max(0, history.size() - minSamplesForPattern),
                history.size());

        // v2.9.4: Skip linear movement (running straight) — not an AFK pattern.
        // Exception: linear movement in water = water current; analysis must continue.
        if (linearMovementExclusionEnabled && isLinearMovement(recentHistory)) {
            boolean inWaterContext = isPlayerMostlyInWater(recentHistory, snap.inWater());
            if (!inWaterContext) {
                if (plugin.getConfigManager().isDebugEnabled()) {
                    plugin.getLogger().info("[PatternDetector] Skipping " + snap.playerName() +
                            " - linear movement on land detected (running straight)");
                }
                patternViolations.computeIfPresent(uuid, (k, v) -> Math.max(0, v - 1));
                patternData.lastAnalysis = System.currentTimeMillis();
                return;
            }
            if (plugin.getConfigManager().isDebugEnabled()) {
                plugin.getLogger().info("[PatternDetector] " + snap.playerName() +
                        " - linear movement but mostly in water, continuing analysis (possible AFK pool current)");
            }
        }

        boolean suspiciousPattern = false;
        String detectionReason = "";

        if (detectWaterCirclePattern(recentHistory)) {
            suspiciousPattern = true;
            detectionReason = "water_circle";
            patternData.waterCircleDetections++;
        }

        if (detectConfinedSpacePattern(recentHistory)) {
            suspiciousPattern = true;
            detectionReason = "confined_space";
            patternData.confinedSpaceDetections++;
        }

        if (detectRepetitivePattern(recentHistory)) {
            suspiciousPattern = true;
            detectionReason = "repetitive_movement";
            patternData.repetitivePatternDetections++;
        }

        if (detectPendulumPattern(recentHistory)) {
            suspiciousPattern = true;
            detectionReason = "pendulum_movement";
            patternData.pendulumDetections++;
        }

        // v2.4: Large pool check uses full history so bounding-box covers the full circuit.
        if (detectLargeAFKPool(snap, history)) {
            suspiciousPattern = true;
            detectionReason = "large_afk_pool";
            patternData.largePoolDetections++;
        }

        // v2.4: Keystroke timeout — computed from snapshot values, no Bukkit API needed.
        if (keystrokeTimeoutDetectionEnabled) {
            long timeSinceKeystroke = System.currentTimeMillis() - snap.lastKeystrokeTime();
            if (snap.lastKeystrokeTime() > 0 && timeSinceKeystroke > snap.keystrokeTimeoutMs()) {
                suspiciousPattern = true;
                detectionReason = "keystroke_timeout";
                patternData.keystrokeTimeouts++;
            }
        }

        if (suspiciousPattern) {
            handleSuspiciousPattern(snap.uuid(), snap.playerName(), snap.player(), detectionReason, patternData);
        } else {
            patternViolations.computeIfPresent(uuid, (k, v) -> Math.max(0, v - 1));
        }

        patternData.lastAnalysis = System.currentTimeMillis();
    }

    // ==================== v2.9.4 NEW: False Positive Reduction Methods ====================

    /**
     * v2.9.4 NEW: Checks if pattern detection should be skipped due to recent active gameplay.
     * Active gameplay includes: breaking/placing blocks, chat, commands, item interactions, combat.
     * This prevents false positives when players are actively playing but happen to move in
     * patterns similar to AFK behaviors (e.g., running in their base, exploring tunnels).
     *
     * @param player The player to check
     * @return true if recent activity warrants skipping pattern detection
     */
    private boolean shouldSkipDueToRecentActivity(PlayerAnalysisSnapshot snap) {
        if (activityGracePeriodMs <= 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        // All timestamps pre-fetched on main thread — no Bukkit or MovementListener calls here.
        if (snap.lastCommandTime() > 0 && (now - snap.lastCommandTime()) < activityGracePeriodMs) {
            return true;
        }
        if (snap.lastHeadRotationTime() > 0 && (now - snap.lastHeadRotationTime()) < (activityGracePeriodMs / 2)) {
            return true;
        }
        if (snap.lastJumpTime() > 0 && (now - snap.lastJumpTime()) < (activityGracePeriodMs / 3)) {
            return true;
        }
        if (snap.lastKeystrokeTime() > 0 && (now - snap.lastKeystrokeTime()) < (activityGracePeriodMs / 2)) {
            return true;
        }
        return false;
    }

    /**
     * v2.9.4 NEW: Detects if the player is moving in a predominantly linear direction.
     * Linear movement (running straight) is NOT an AFK pattern - it indicates active exploration,
     * traveling, or running through areas like forests, tunnels, paths, etc.
     *
     * AFK patterns are characterized by:
     * - Circular or confined movement
     * - High repetition (returning to same spots)
     * - Low direction variance over time
     *
     * Linear movement is characterized by:
     * - Consistent direction (low direction variance)
     * - Large travel distance
     * - No returning to previous positions
     *
     * @param history Movement history to analyze
     * @return true if movement appears to be linear (running straight)
     */
    private boolean isLinearMovement(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 10) {
            return false;
        }

        // Create defensive copy
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        // Calculate total travel distance
        double totalDistance = 0.0;
        for (int i = 1; i < safeCopy.size(); i++) {
            MovementListener.LocationSnapshot prev = safeCopy.get(i - 1);
            MovementListener.LocationSnapshot curr = safeCopy.get(i);
            totalDistance += Math.sqrt(
                    Math.pow(curr.x - prev.x, 2) +
                    Math.pow(curr.z - prev.z, 2));
        }

        // Calculate straight-line distance from start to end
        MovementListener.LocationSnapshot first = safeCopy.get(0);
        MovementListener.LocationSnapshot last = safeCopy.get(safeCopy.size() - 1);
        double straightLineDistance = Math.sqrt(
                Math.pow(last.x - first.x, 2) +
                Math.pow(last.z - first.z, 2));

        // If straight-line distance is close to total distance, movement is linear
        // Ratio close to 1.0 = very linear movement
        double linearityRatio = totalDistance > 0.1 ? (straightLineDistance / totalDistance) : 0.0;

        // Also check direction variance
        double directionVariance = calculateDirectionVariance(safeCopy);

        // Movement is considered linear if:
        // 1. Linearity ratio is high (>0.7 means path is mostly straight)
        // 2. Direction variance is low (below threshold)
        // 3. Total distance is significant (not standing still)
        boolean isLinear = linearityRatio > 0.7 &&
                directionVariance < linearMovementThreshold &&
                totalDistance > 5.0; // At least 5 blocks traveled

        if (plugin.getConfigManager().isDebugEnabled() && totalDistance > 1.0) {
            plugin.getLogger().info(String.format(
                    "[DEBUG_Linear] linearity=%.2f, variance=%.3f, distance=%.1f, isLinear=%s",
                    linearityRatio, directionVariance, totalDistance, isLinear));
        }

        return isLinear;
    }

    /**
     * v2.9.4 NEW: Calculates the variance in movement direction over the history.
     * Low variance = consistent direction (linear movement)
     * High variance = changing directions (could be circular/repetitive pattern)
     *
     * @param history Movement history to analyze
     * @return Direction variance (0.0 = perfectly straight, higher = more varied)
     */
    private double calculateDirectionVariance(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 3) {
            return 0.0;
        }

        List<Double> angles = new java.util.ArrayList<>();

        for (int i = 1; i < history.size(); i++) {
            MovementListener.LocationSnapshot prev = history.get(i - 1);
            MovementListener.LocationSnapshot curr = history.get(i);

            double deltaX = curr.x - prev.x;
            double deltaZ = curr.z - prev.z;

            // Only calculate angle if there's meaningful movement
            if (Math.abs(deltaX) > 0.05 || Math.abs(deltaZ) > 0.05) {
                angles.add(Math.atan2(deltaZ, deltaX));
            }
        }

        if (angles.size() < 2) {
            return 0.0;
        }

        // Calculate variance in angles
        double sumAngleDiff = 0.0;
        for (int i = 1; i < angles.size(); i++) {
            double diff = Math.abs(angles.get(i) - angles.get(i - 1));
            // Normalize angle difference (handle wrap-around at ±π)
            if (diff > Math.PI) {
                diff = 2 * Math.PI - diff;
            }
            sumAngleDiff += diff;
        }

        // Return average angle change (normalized to 0-1 scale roughly)
        return sumAngleDiff / (angles.size() - 1) / Math.PI;
    }

    // ==================== End v2.9.4 Methods ====================

    private boolean detectWaterCirclePattern(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 8)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        // The original list can be modified by other threads during stream operations
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        // Calculate center point of movement using thread-safe copy
        double centerX = safeCopy.stream().mapToDouble(pos -> pos.x).average().orElse(0);
        double centerZ = safeCopy.stream().mapToDouble(pos -> pos.z).average().orElse(0);

        // Check if all movements are within circle radius
        boolean allWithinRadius = safeCopy.stream().allMatch(pos -> {
            double distance = Math.sqrt(Math.pow(pos.x - centerX, 2) + Math.pow(pos.z - centerZ, 2));
            return distance <= waterCircleRadius;
        });

        if (!allWithinRadius)
            return false;

        // Check for circular movement pattern using thread-safe copy
        int circularMovements = 0;
        for (int i = 1; i < safeCopy.size(); i++) {
            MovementListener.LocationSnapshot prev = safeCopy.get(i - 1);
            MovementListener.LocationSnapshot curr = safeCopy.get(i);

            // Calculate angle change
            double angle1 = Math.atan2(prev.z - centerZ, prev.x - centerX);
            double angle2 = Math.atan2(curr.z - centerZ, curr.x - centerX);
            double angleDiff = Math.abs(angle2 - angle1);

            // Normalize angle difference
            if (angleDiff > Math.PI)
                angleDiff = 2 * Math.PI - angleDiff;

            // If angle change is consistent (suggesting circular movement)
            if (angleDiff > 0.1 && angleDiff < Math.PI / 2) {
                circularMovements++;
            }
        }

        return circularMovements >= (safeCopy.size() * 0.6); // 60% of movements should be circular
    }

    private boolean detectConfinedSpacePattern(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < minSamplesForPattern)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        // Calculate bounding box of movement using thread-safe copy
        double minX = safeCopy.stream().mapToDouble(pos -> pos.x).min().orElse(0);
        double maxX = safeCopy.stream().mapToDouble(pos -> pos.x).max().orElse(0);
        double minZ = safeCopy.stream().mapToDouble(pos -> pos.z).min().orElse(0);
        double maxZ = safeCopy.stream().mapToDouble(pos -> pos.z).max().orElse(0);

        double areaX = maxX - minX;
        double areaZ = maxZ - minZ;

        // Check if movement is confined to small area
        return areaX <= confinedSpaceThreshold && areaZ <= confinedSpaceThreshold;
    }

    private boolean detectRepetitivePattern(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 12)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        // Split history into segments and compare similarity using thread-safe copy
        int segmentSize = safeCopy.size() / 3;
        List<MovementListener.LocationSnapshot> segment1 = new java.util.ArrayList<>(safeCopy.subList(0, segmentSize));
        List<MovementListener.LocationSnapshot> segment2 = new java.util.ArrayList<>(
                safeCopy.subList(segmentSize, segmentSize * 2));
        List<MovementListener.LocationSnapshot> segment3 = new java.util.ArrayList<>(
                safeCopy.subList(segmentSize * 2, segmentSize * 3));

        double similarity12 = calculatePatternSimilarity(segment1, segment2);
        double similarity23 = calculatePatternSimilarity(segment2, segment3);
        double similarity13 = calculatePatternSimilarity(segment1, segment3);

        // If segments are highly similar, it's likely a repetitive pattern
        return (similarity12 > repetitiveMovementThreshold ||
                similarity23 > repetitiveMovementThreshold ||
                similarity13 > repetitiveMovementThreshold);
    }

    private boolean detectPendulumPattern(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 10)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        int backAndForthCount = 0;

        for (int i = 2; i < safeCopy.size(); i++) {
            MovementListener.LocationSnapshot pos1 = safeCopy.get(i - 2);
            MovementListener.LocationSnapshot pos2 = safeCopy.get(i - 1);
            MovementListener.LocationSnapshot pos3 = safeCopy.get(i);

            // Check for back-and-forth movement (A -> B -> A pattern)
            double dist12 = calculateDistance(pos1, pos2);
            double dist23 = calculateDistance(pos2, pos3);
            double dist13 = calculateDistance(pos1, pos3);

            // If player moves away then back to nearly same position
            if (dist12 > 0.5 && dist23 > 0.5 && dist13 < 0.5) {
                backAndForthCount++;
            }
        }

        return backAndForthCount >= (safeCopy.size() * 0.3); // 30% of movements are back-and-forth
    }

    // v2.4 NEW: Large AFK pool detection methods

    /**
     * Detects large AFK pools (20x10+ blocks) that bypass traditional confined
     * space detection.
     * This method identifies pools that are too large for the standard confined
     * space threshold
     * but still represent artificial AFK setups.
     * 
     * Detection criteria:
     * 1. Movement area larger than small pool threshold but smaller than large pool
     * threshold
     * 2. Player is in water for extended periods
     * 3. Movement patterns suggest water current automation
     * 4. No manual keystrokes detected for extended periods
     * 
     * @param player  The player being analyzed
     * @param history Recent movement history
     * @return true if large AFK pool pattern detected
     */
    private boolean detectLargeAFKPool(PlayerAnalysisSnapshot snap, List<MovementListener.LocationSnapshot> history) {
        if (!largePoolDetectionEnabled) {
            return false;
        }
        if (history.size() < minSamplesForLargePool)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        // Calculate bounding box of movement area using thread-safe copy
        double minX = safeCopy.stream().mapToDouble(pos -> pos.x).min().orElse(0);
        double maxX = safeCopy.stream().mapToDouble(pos -> pos.x).max().orElse(0);
        double minZ = safeCopy.stream().mapToDouble(pos -> pos.z).min().orElse(0);
        double maxZ = safeCopy.stream().mapToDouble(pos -> pos.z).max().orElse(0);

        double areaX = maxX - minX;
        double areaZ = maxZ - minZ;
        double totalArea = areaX * areaZ;

        // Check if movement area suggests large AFK pool
        boolean isLargePoolSize = (areaX > confinedSpaceThreshold || areaZ > confinedSpaceThreshold) &&
                (totalArea <= largePoolThreshold * largePoolThreshold);

        if (!isLargePoolSize)
            return false;

        // Check historical water presence (Fix #2: use recorded inWater flags, not a snapshot).
        // Rectangular pools fail an automatic-movement check at corners, so we do NOT require
        // detectAutomaticMovementPattern() anymore. The three conditions below are sufficient
        // and robust: large area + mostly in water + no manual keystrokes for timeout period.
        boolean mostlyInWater = isPlayerMostlyInWater(safeCopy, snap.inWater());
        if (!mostlyInWater)
            return false;

        boolean hasKeystrokeTimeout = snap.lastKeystrokeTime() > 0 &&
                (System.currentTimeMillis() - snap.lastKeystrokeTime()) > snap.keystrokeTimeoutMs();

        // Debug logging (includes auto-movement for informational purposes only)
        if (plugin.getConfigManager().isDebugEnabled()) {
            boolean autoMove = detectAutomaticMovementPattern(safeCopy);
            plugin.getLogger().info(String.format(
                    "[DEBUG_LargePool] %s: area=%.1fx%.1f (%.1f), inWater=%s, keystrokeTimeout=%s, autoMove(info)=%s",
                    snap.playerName(), areaX, areaZ, totalArea, mostlyInWater, hasKeystrokeTimeout, autoMove));
        }

        return hasKeystrokeTimeout;
    }

    /**
     * Checks if the player was mostly in water during the recorded movement history.
     * Uses the {@code inWater} flag stored in each {@link MovementListener.LocationSnapshot}
     * (recorded at the time of the PlayerMoveEvent on the main thread) rather than the
     * player's current block state, which is unreliable when the analysis runs async and
     * the player may momentarily be at the pool edge.
     *
     * @param player  The player to check (used as fallback when history is empty)
     * @param history Already-snapshotted movement history (stable list, safe to iterate)
     * @return true if ≥ 60 % of recorded positions were in water
     */
    private boolean isPlayerMostlyInWater(List<MovementListener.LocationSnapshot> history,
                                           boolean inWaterSnapshot) {
        if (history == null || history.isEmpty()) {
            // No history yet: use the snapshot captured on the main thread.
            // This avoids calling player.isInWater() from the async analysis thread.
            return inWaterSnapshot;
        }
        long inWaterCount = history.stream().filter(s -> s.inWater).count();
        return (double) inWaterCount / history.size() >= 0.60;
    }

    /**
     * Detects automatic movement patterns typical of water currents in AFK pools.
     * Automatic movement has consistent velocity and fewer direction changes.
     * 
     * @param history Movement history to analyze
     * @return true if movement appears to be automatic (water current)
     */
    private boolean detectAutomaticMovementPattern(List<MovementListener.LocationSnapshot> history) {
        if (history.size() < 10)
            return false;

        // PROFESSIONAL FIX: Create defensive copy to prevent
        // ConcurrentModificationException
        List<MovementListener.LocationSnapshot> safeCopy = new java.util.ArrayList<>(history);

        double totalVelocityVariance = 0.0;
        double totalDirectionChanges = 0.0;
        int validMeasurements = 0;

        for (int i = 1; i < safeCopy.size(); i++) {
            MovementListener.LocationSnapshot prev = safeCopy.get(i - 1);
            MovementListener.LocationSnapshot curr = safeCopy.get(i);

            double deltaX = curr.x - prev.x;
            double deltaZ = curr.z - prev.z;
            double velocity = Math.sqrt(deltaX * deltaX + deltaZ * deltaZ);

            if (velocity > 0.01) { // Only analyze when there's movement
                // Calculate velocity variance (automatic movement has consistent velocity)
                if (validMeasurements > 0) {
                    // Simple variance approximation
                    totalVelocityVariance += Math.abs(velocity - 0.1); // 0.1 is typical water current speed
                }

                // Calculate direction changes (automatic movement has fewer changes)
                if (i > 1) {
                    MovementListener.LocationSnapshot prevPrev = safeCopy.get(i - 2); // Fix #3: use safeCopy, not the parameter `history`
                    double prevAngle = Math.atan2(prev.z - prevPrev.z, prev.x - prevPrev.x);
                    double currAngle = Math.atan2(deltaZ, deltaX);

                    double angleDiff = Math.abs(currAngle - prevAngle);
                    if (angleDiff > Math.PI)
                        angleDiff = 2 * Math.PI - angleDiff;

                    totalDirectionChanges += angleDiff;
                }

                validMeasurements++;
            }
        }

        if (validMeasurements < 5)
            return false;

        double avgVelocityVariance = totalVelocityVariance / validMeasurements;
        double avgDirectionChange = totalDirectionChanges / Math.max(1, validMeasurements - 1);

        // Automatic movement has low velocity variance and low direction changes
        boolean lowVelocityVariance = avgVelocityVariance < 0.05;
        boolean lowDirectionChanges = avgDirectionChange < 0.3;

        return lowVelocityVariance && lowDirectionChanges;
    }

    private double calculatePatternSimilarity(List<MovementListener.LocationSnapshot> pattern1,
            List<MovementListener.LocationSnapshot> pattern2) {
        if (pattern1.size() != pattern2.size())
            return 0.0;

        double totalSimilarity = 0.0;
        int comparisons = 0;

        for (int i = 0; i < pattern1.size(); i++) {
            MovementListener.LocationSnapshot pos1 = pattern1.get(i);
            MovementListener.LocationSnapshot pos2 = pattern2.get(i);

            double distance = calculateDistance(pos1, pos2);
            double similarity = Math.max(0, 1.0 - (distance / 10.0)); // Normalize to 0-1

            totalSimilarity += similarity;
            comparisons++;
        }

        return comparisons > 0 ? totalSimilarity / comparisons : 0.0;
    }

    private double calculateDistance(MovementListener.LocationSnapshot pos1,
            MovementListener.LocationSnapshot pos2) {
        return Math.sqrt(Math.pow(pos2.x - pos1.x, 2) +
                Math.pow(pos2.y - pos1.y, 2) +
                Math.pow(pos2.z - pos1.z, 2));
    }

    private void handleSuspiciousPattern(UUID uuid, String playerName, Player player,
                                          String detectionReason, PatternData patternData) {
        // uuid and playerName come from the snapshot (pre-fetched on main thread).
        // player is an opaque handle used only to schedule the action on the entity thread below.

        // Thread-safe increment of violations (can be called from async thread)
        final int violations = patternViolations.compute(uuid, (k, v) -> (v == null ? 0 : v) + 1);

        if (plugin.getConfigManager().isDebugEnabled()) {
            plugin.getLogger().warning("[PatternDetector] Suspicious " + detectionReason +
                    " pattern detected for " + playerName +
                    " (Violations: " + violations + "/" + maxPatternViolations + ")");
        }

        AFKLogger.logActivity("Pattern Detection: " + playerName + " - " + detectionReason +
                " (violations: " + violations + ")");

        // Prepare event data (can be done in async thread - NO entity access here)
        Map<String, Object> additionalData = new HashMap<>();
        additionalData.put("reason", detectionReason);
        additionalData.put("violations", violations);
        additionalData.put("totalDetections", patternData.getTotalDetections());

        PlayerAFKPatternDetectedEvent.PatternType patternType = mapPatternType(detectionReason);
        double confidence = computeConfidence(detectionReason, violations);

        // CRITICAL FIX: Execute ALL event firing and post-processing synchronously on
        // main thread
        // Paper 1.21.8 requires events to be fired from main thread, not async
        // IMPORTANT: ALL player entity access must happen inside runTaskForEntity
        // (including getLocation)
        plugin.getPlatformScheduler().runTaskForEntity(player, () -> {
            // Re-verify player is still online (they might have disconnected during async
            // analysis)
            if (!player.isOnline()) {
                return;
            }

            // Get player location NOW in main thread (safe entity access)
            Location detectionLocation = player.getLocation().clone();

            // Create and fire event synchronously
            PlayerAFKPatternDetectedEvent patternEvent = new PlayerAFKPatternDetectedEvent(
                    player,
                    patternType,
                    confidence,
                    violations,
                    patternAnalysisIntervalMs,
                    detectionLocation,
                    patternData,
                    additionalData);

            if (plugin.getConfigManager().isPatternDetectionEventsEnabled()) {
                plugin.getServer().getPluginManager().callEvent(patternEvent);
            }

            // Record detection (thread-safe map operation)
            recordDetectedPattern(player, patternEvent);

            // Check if event was cancelled by listeners
            if (patternEvent.isCancelled()) {
                return;
            }

            // v2.9.4 NEW: Send notifications to admins if configured
            if (plugin.getConfigManager().shouldSendPatternAlertsToAdmins()) {
                sendAdminNotification(player, detectionReason, violations, confidence);
            }

            // v2.9.4 NEW: Notify player on detection if configured
            if (plugin.getConfigManager().shouldNotifyPlayerOnPatternDetection()) {
                String message = patternEvent.getCustomMessage() != null ? patternEvent.getCustomMessage()
                        : "§c[AntiAFK] Suspicious movement pattern detected: " + detectionReason;
                if (!message.trim().isEmpty()) player.sendMessage(message);
            }

            // Process suggested action from event
            if (processSuggestedAction(player, patternEvent)) {
                patternViolations.put(uuid, 0);
                return;
            }

            // Take action based on violation count
            if (violations >= maxPatternViolations) {
                // v2.9.4 NEW: Notify player on violation if configured
                if (plugin.getConfigManager().shouldNotifyPlayerOnViolation()) {
                    String violationMessage = patternEvent.getCustomMessage() != null ? patternEvent.getCustomMessage()
                            : "§c[AntiAFK] Maximum pattern violations reached (" + violations + "/"
                                    + maxPatternViolations + ")";
                    if (!violationMessage.trim().isEmpty()) player.sendMessage(violationMessage);
                }

                // PROFESSIONAL FIX: Execute configured AFK action (kick/teleport) instead of
                // just marking AFK
                // This ensures pattern detection triggers the same action as regular AFK
                // detection
                afkManager.executeAFKAction(player, detectionReason);

                // v2.9.4 NEW: Notify player on action if configured
                // (v3.3: not for mark-only players, no action was executed for them)
                if (plugin.getConfigManager().shouldNotifyPlayerOnAction()
                        && !afkManager.isPatternMarkOnly(player)) {
                    String actionMessage = patternEvent.getCustomMessage() != null ? patternEvent.getCustomMessage()
                            : "§c[AntiAFK] Suspicious movement pattern detected. AFK action executed.";
                    if (!actionMessage.trim().isEmpty()) player.sendMessage(actionMessage);
                }

                // Log the action
                AFKLogger.logActivity("Forced AFK due to pattern violations: " + playerName +
                        " (" + detectionReason + ")");

                // Reset violations after action (thread-safe)
                patternViolations.put(uuid, 0);
            }
        });
    }

    /**
     * v2.9.4 NEW: Sends pattern detection notifications to online admins with the
     * required permission.
     * This allows staff to monitor suspicious activity without spamming regular
     * players.
     * 
     * @param player          The player who triggered the pattern detection
     * @param detectionReason The type of pattern detected
     * @param violations      Current violation count
     * @param confidence      Detection confidence level (0.0 to 1.0)
     */
    private void sendAdminNotification(Player player, String detectionReason, int violations, double confidence) {
        String permission = plugin.getConfigManager().getAdminNotificationPermission();
        if (permission == null || permission.trim().isEmpty()) {
            return; // No permission configured, skip admin notifications
        }

        String adminMessage = String.format(
                "§6[AntiAFK Admin] §e%s §7detected for §e%s §7(Violations: §c%d§7/§c%d§7, Confidence: §a%.0f%%§7)",
                detectionReason.replace("_", " "),
                player.getName(),
                violations,
                maxPatternViolations,
                confidence * 100);

        // Send to all online players with the admin notification permission
        plugin.getServer().getOnlinePlayers().stream()
                .filter(p -> p.hasPermission(permission))
                .forEach(admin -> admin.sendMessage(adminMessage));
    }

    public void clearPlayerData(Player player) {
        UUID uuid = player.getUniqueId();
        playerPatterns.remove(uuid);
        patternViolations.remove(uuid);
        recentDetections.remove(uuid);
    }

    public PatternData getPlayerPatternData(Player player) {
        return playerPatterns.get(player.getUniqueId());
    }

    public void shutdown() {
        if (analysisTask != null && !analysisTask.isCancelled()) {
            analysisTask.cancel();
            plugin.getLogger().info("PatternDetector analysis task cancelled.");
        }
        playerPatterns.clear();
        patternViolations.clear();
        recentDetections.clear();
    }

    public List<DetectedPatternRecord> getRecentDetections(Player player) {
        if (player == null) {
            return Collections.emptyList();
        }
        Deque<DetectedPatternRecord> deque = recentDetections.get(player.getUniqueId());
        if (deque == null || deque.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<>(deque);
    }

    private boolean processSuggestedAction(Player player, PlayerAFKPatternDetectedEvent event) {
        PlayerAFKPatternDetectedEvent.PatternAction action = event.getSuggestedAction();
        if (action == null) {
            return false;
        }

        String defaultMessage = "§c[AntiAFK] Suspicious pattern detected. Please remain active.";
        switch (action) {
            case LOG_ONLY:
                return false;
            case NO_ACTION:
                return true;
            case WARN_PLAYER: {
                String warnMsg = event.getCustomMessage() != null ? event.getCustomMessage() : defaultMessage;
                if (!warnMsg.trim().isEmpty()) player.sendMessage(warnMsg);
                return true;
            }
            case FORCE_AFK:
                afkManager.forceSetAutoAFKState(player, true, "pattern_" + event.getPatternType().name().toLowerCase());
                return true;
            case KICK_PLAYER:
                if (player.isOnline()) {
                    player.kickPlayer(event.getCustomMessage() != null ? event.getCustomMessage() : defaultMessage);
                }
                return true;
            case TELEPORT_AWAY:
                afkManager.executeAFKAction(player, "pattern_" + event.getPatternType().name().toLowerCase());
                return true;
            case FREEZE_PLAYER: {
                String freezeMsg = event.getCustomMessage() != null ? event.getCustomMessage() : defaultMessage;
                if (!freezeMsg.trim().isEmpty()) player.sendMessage(freezeMsg);
                return true;
            }
            case CUSTOM_COMMAND:
                if (event.getCustomMessage() != null && !event.getCustomMessage().isEmpty()) {
                    String command = event.getCustomMessage().replace("{player}", player.getName());
                    plugin.getServer().dispatchCommand(plugin.getServer().getConsoleSender(), command);
                    return true;
                }
                return false;
            case NOTIFY_STAFF:
                String notify = event.getCustomMessage() != null ? event.getCustomMessage()
                        : ("[AntiAFK] " + player.getName() + " flagged for pattern " + event.getPatternType().name());
                plugin.getServer().getOnlinePlayers().stream()
                        .filter(p -> p.hasPermission("antiafkplus.admin"))
                        .forEach(p -> p.sendMessage(notify));
                return true;
            default:
                return false;
        }
    }

    private void recordDetectedPattern(Player player, PlayerAFKPatternDetectedEvent event) {
        if (player == null || event == null) {
            return;
        }
        UUID uuid = player.getUniqueId();

        // Thread-safe: Use ConcurrentLinkedDeque for thread-safe operations
        Deque<DetectedPatternRecord> detections = recentDetections.computeIfAbsent(
                uuid, k -> new java.util.concurrent.ConcurrentLinkedDeque<>());

        detections.addLast(new DetectedPatternRecord(
                event.getPatternType(),
                event.getConfidence(),
                System.currentTimeMillis(),
                event.getViolationCount(),
                event.getDetectionTimespan(),
                event.getDetectionLocation(),
                event.getAdditionalData(),
                event.isCancelled()));

        // Remove old detections if exceeding limit
        while (detections.size() > MAX_STORED_PATTERN_DETECTIONS) {
            detections.removeFirst();
        }
    }

    private PlayerAFKPatternDetectedEvent.PatternType mapPatternType(String detectionReason) {
        if (detectionReason == null) {
            return PlayerAFKPatternDetectedEvent.PatternType.CUSTOM;
        }
        return switch (detectionReason.toLowerCase()) {
            case "water_circle" -> PlayerAFKPatternDetectedEvent.PatternType.WATER_CIRCLE;
            case "confined_space" -> PlayerAFKPatternDetectedEvent.PatternType.CONFINED_SPACE;
            case "repetitive", "repetitive_pattern" -> PlayerAFKPatternDetectedEvent.PatternType.REPETITIVE_MOVEMENT;
            case "pendulum" -> PlayerAFKPatternDetectedEvent.PatternType.PENDULUM_MOVEMENT;
            case "large_afk_pool" -> PlayerAFKPatternDetectedEvent.PatternType.COMBINED_PATTERNS;
            case "keystroke_timeout" -> PlayerAFKPatternDetectedEvent.PatternType.AUTOCLICK_PATTERN;
            case "mining_pattern" -> PlayerAFKPatternDetectedEvent.PatternType.MINING_PATTERN;
            default -> PlayerAFKPatternDetectedEvent.PatternType.CUSTOM;
        };
    }

    private double computeConfidence(String detectionReason, int violations) {
        double base;
        if (detectionReason == null) {
            base = 0.6;
        } else {
            switch (detectionReason.toLowerCase()) {
                case "water_circle":
                    base = 0.85;
                    break;
                case "confined_space":
                    base = 0.75;
                    break;
                case "repetitive":
                case "repetitive_pattern":
                    base = 0.7;
                    break;
                case "pendulum":
                    base = 0.65;
                    break;
                case "large_afk_pool":
                    base = 0.8;
                    break;
                case "keystroke_timeout":
                    base = 0.7;
                    break;
                case "mining_pattern":
                    base = 0.8;
                    break;
                default:
                    base = 0.6;
            }
        }
        return Math.min(1.0, base + Math.max(0, violations - 1) * 0.05);
    }

    // Inner class for storing pattern detection data
    public static class PatternData {
        public int waterCircleDetections = 0;
        public int confinedSpaceDetections = 0;
        public int repetitivePatternDetections = 0;
        public int pendulumDetections = 0;

        // v2.4 NEW: Large AFK pool detection counters
        public int largePoolDetections = 0;
        public int keystrokeTimeouts = 0;

        public long lastAnalysis = 0;
        public long firstDetection = 0;

        public int getTotalDetections() {
            return waterCircleDetections + confinedSpaceDetections +
                    repetitivePatternDetections + pendulumDetections +
                    largePoolDetections + keystrokeTimeouts; // v2.4: Include new detection types
        }

        public String getMostCommonPattern() {
            int max = Math.max(Math.max(waterCircleDetections, confinedSpaceDetections),
                    Math.max(repetitivePatternDetections,
                            Math.max(pendulumDetections,
                                    Math.max(largePoolDetections, keystrokeTimeouts)))); // v2.4: Include new types

            if (max == 0)
                return "none";
            if (max == waterCircleDetections)
                return "water_circle";
            if (max == confinedSpaceDetections)
                return "confined_space";
            if (max == repetitivePatternDetections)
                return "repetitive";
            if (max == pendulumDetections)
                return "pendulum";
            if (max == largePoolDetections)
                return "large_afk_pool"; // v2.4 NEW
            if (max == keystrokeTimeouts)
                return "keystroke_timeout"; // v2.4 NEW
            return "unknown";
        }
    }

    public static class DetectedPatternRecord {
        private final PlayerAFKPatternDetectedEvent.PatternType patternType;
        private final double confidence;
        private final long timestamp;
        private final int violationCount;
        private final long detectionTimespan;
        private final Location location;
        private final Map<String, Object> additionalData;
        private final boolean cancelled;

        public DetectedPatternRecord(PlayerAFKPatternDetectedEvent.PatternType patternType,
                double confidence,
                long timestamp,
                int violationCount,
                long detectionTimespan,
                Location location,
                Map<String, Object> additionalData,
                boolean cancelled) {
            this.patternType = patternType;
            this.confidence = confidence;
            this.timestamp = timestamp;
            this.violationCount = violationCount;
            this.detectionTimespan = detectionTimespan;
            this.location = location != null ? location.clone() : null;
            this.additionalData = additionalData != null ? new HashMap<>(additionalData) : Collections.emptyMap();
            this.cancelled = cancelled;
        }

        public PlayerAFKPatternDetectedEvent.PatternType getPatternType() {
            return patternType;
        }

        public double getConfidence() {
            return confidence;
        }

        public long getTimestamp() {
            return timestamp;
        }

        public int getViolationCount() {
            return violationCount;
        }

        public long getDetectionTimespan() {
            return detectionTimespan;
        }

        public Location getLocation() {
            return location != null ? location.clone() : null;
        }

        public Map<String, Object> getAdditionalData() {
            return Collections.unmodifiableMap(additionalData);
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }
}
