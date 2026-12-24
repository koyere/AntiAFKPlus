package me.koyere.antiafkplus.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import me.koyere.antiafkplus.AntiAFKPlus;

/**
 * ConfigManager v3.0 - Handles loading and providing access to plugin
 * configuration (config.yml) and localized messages via language files.
 */
public class ConfigManager {

    /**
     * Canonical set of AFK action types accepted by the runtime action pipeline
     * ({@code AFKManager#applyGlobalAction} / {@code AFKManager#applyZoneAction} /
     * {@code AFKManager#resolveStageAction}), including the documented aliases
     * {@code MARK} and {@code TRANSFER}.
     *
     * <p>This MUST stay in sync with {@code PlayerAFKKickEvent.KickAction}. Before v3.3 the
     * validator only knew about KICK / TELEPORT / MARK_AFK_ONLY / NONE, so perfectly valid
     * setups using {@code COMMAND}, {@code GAMEMODE} or {@code TRANSFER_SERVER} logged a
     * misleading "Unknown afk-action.type ... Defaulting to KICK." warning on every startup and
     * reload while the action actually executed correctly.</p>
     */
    private static final Set<String> VALID_AFK_ACTIONS = Set.of(
            "KICK", "TELEPORT", "GAMEMODE", "COMMAND",
            "MARK_AFK_ONLY", "MARK", "TRANSFER_SERVER", "TRANSFER", "NONE");

    /** Human-readable action list used in validation warning messages. */
    private static final String VALID_AFK_ACTIONS_DISPLAY =
            "KICK, TELEPORT, GAMEMODE, COMMAND, MARK_AFK_ONLY, TRANSFER_SERVER, NONE";

    private final AntiAFKPlus plugin;
    private FileConfiguration config; // For config.yml

    // General settings
    private int defaultAfkTime;
    private int afkCheckIntervalSeconds;
    private int maxVoluntaryAfkTimeSeconds;

    // Feature toggles & behavior
    private boolean debugEnabled;
    private boolean blockPickupWhileAFK;
    private boolean autoclickDetectionEnabled;
    private boolean broadcastAfkStateChanges;
    private boolean afkCommandTitlesEnabled;
    private boolean autoAfkTitlesEnabled;
    private boolean afkIgnoredForSleep;
    private boolean logAfkStateChanges;

    // Pattern detection module toggle (single source of truth)
    private boolean patternDetectionModuleEnabled;
    private boolean largePoolDetectionEnabled;
    private boolean keystrokeTimeoutDetectionEnabled;

    // Pattern detection specific settings
    private double waterCircleRadius;
    private int minSamplesForPattern;
    private double confinedSpaceThreshold;
    private long patternAnalysisInterval;
    private double repetitiveMovementThreshold;
    private int maxPatternViolations;
    private double largePoolThreshold;
    private int minSamplesForLargePool;
    private long keystrokeTimeoutMs;

    // v2.9.4 NEW: False positive reduction settings
    private long activityGracePeriodMs;
    private double linearMovementThreshold;
    private double minDirectionVariance;
    private boolean linearMovementExclusionEnabled;

    // v2.9.3 NEW: Pattern detection notification settings
    private boolean notifyPlayerOnDetection;
    private boolean notifyPlayerOnViolation;
    private boolean notifyPlayerOnAction;
    private boolean sendPatternAlertsToAdmins;
    private String adminNotificationPermission;

    // Movement detection thresholds
    private double microMovementThreshold;
    private double headRotationThreshold;
    private long jumpSpamThreshold;
    private int maxJumpsPerPeriod;
    private long jumpResetPeriod;
    private int mobPushMinEntities;

    // Activity scoring weights
    private double movementWeight;
    private double headRotationWeight;
    private double jumpWeight;
    private double commandWeight;

    // Autoclicker specific settings
    private int autoclickClickWindowMs;
    private int autoclickClickThreshold;
    private long autoclickMinIdleTimeMs;
    private String autoclickAction;

    // Event system settings
    private boolean enableAFKStateChangeEvents;
    private boolean enableAFKWarningEvents;
    private boolean enableAFKKickEvents;
    private boolean enablePatternDetectionEvents;

    // Permissions
    private String listCommandPermission;

    // AFK logic related
    private List<Integer> afkWarningTimes;
    private Map<String, Integer> permissionTimes;
    private List<String> enabledWorlds;
    private List<String> disabledWorlds;

    // AFK windows
    private TimeWindowSettings timeWindowSettings;

    // Message strings
    private String messagePlayerNowAFK;
    private String messagePlayerNoLongerAFK;
    private String messageKickWarning;
    private String messageKicked;
    private String messageVoluntaryAFKLimit;
    private String messageAlreadyAFK;
    // Messages for autoclicker
    private String messageAutoclickSetAfk;
    private String messageAutoclickKickReason;
    // Enhanced v2.0 messages
    private String messagePatternDetected;
    private String messageSuspiciousActivity;
    private String messageEnhancedDetectionWarning;
    private String messageAfkWindowActive;

    /**
     * Constructor for ConfigManager.
     * Initializes and loads configurations.
     * 
     * @param plugin The main plugin instance.
     */
    public ConfigManager(AntiAFKPlus plugin) {
        this.plugin = plugin;
        loadConfigValues();
        loadMessages();
    }

    /**
     * Loads values from config.yml into memory.
     * Saves the default config.yml if it doesn't exist and reloads it.
     */
    public void loadConfigValues() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        this.config = plugin.getConfig();

        // General AFK settings
        this.defaultAfkTime = config.getInt("default-afk-time", 300);
        this.afkCheckIntervalSeconds = config.getInt("afk-check-interval-seconds", 5);
        if (this.afkCheckIntervalSeconds <= 0) {
            plugin.getLogger().warning("Config 'afk-check-interval-seconds' must be > 0. Defaulting to 5 seconds.");
            this.afkCheckIntervalSeconds = 5;
        }
        this.maxVoluntaryAfkTimeSeconds = config.getInt("max-afk-duration-seconds",
                config.getInt("max-voluntary-afk-time-seconds", 600));

        // Feature toggles
        this.debugEnabled = config.getBoolean("debug", false);
        this.blockPickupWhileAFK = config.getBoolean("block-pickup-while-afk", true);
        this.broadcastAfkStateChanges = config.getBoolean("broadcast-afk-state-changes", true);
        // Defaults to true so servers that never touch this key keep the pre-3.3 behavior.
        this.afkCommandTitlesEnabled = config.getBoolean("afk-command-titles", true);
        this.autoAfkTitlesEnabled = config.getBoolean("auto-afk-titles", false);
        // Opt-in: defaults to false so upgrading never changes how a server skips the night.
        this.afkIgnoredForSleep = config.getBoolean("ignore-afk-players-for-sleep", false);
        // Defaults to true so servers that never touch this key keep logging as before.
        this.logAfkStateChanges = config.getBoolean("log-afk-state-changes", true);

        // Module-level toggles for pattern detection (single source of truth)
        loadPatternDetectionModuleSettings();

        // Autoclick detection toggle (read from module config)
        this.autoclickDetectionEnabled = config.getBoolean("modules.autoclick-detection.enabled", true);

        // Pattern detection settings
        loadPatternDetectionSettings();

        // Movement detection thresholds
        loadMovementDetectionSettings();

        // Activity scoring weights
        loadActivityScoringSettings();

        // Autoclicker specific settings
        loadAutoclickSettings();

        // Event system settings
        loadEventSystemSettings();

        // Commands and permissions
        this.listCommandPermission = config.getString("list-command-permission", "antiafkplus.list");

        // AFK warnings and times
        loadAFKTimingSettings();

        // World settings
        loadWorldSettings();

        // AFK windows
        loadAfkWindowSettings();
    }

    private void loadPatternDetectionModuleSettings() {
        this.patternDetectionModuleEnabled = config.getBoolean("modules.pattern-detection.enabled", true);
        this.largePoolDetectionEnabled = config.getBoolean("modules.pattern-detection.large-pool-detection", true);
        this.keystrokeTimeoutDetectionEnabled = config
                .getBoolean("modules.pattern-detection.keystroke-timeout-detection", true);

        // v2.9.4 NEW: Load notification settings
        this.notifyPlayerOnDetection = config
                .getBoolean("modules.pattern-detection.notifications.notify-player-on-detection", false);
        this.notifyPlayerOnViolation = config
                .getBoolean("modules.pattern-detection.notifications.notify-player-on-violation", false);
        this.notifyPlayerOnAction = config.getBoolean("modules.pattern-detection.notifications.notify-player-on-action",
                false);
        this.sendPatternAlertsToAdmins = config.getBoolean("modules.pattern-detection.notifications.send-to-admins",
                true);
        this.adminNotificationPermission = config.getString(
                "modules.pattern-detection.notifications.admin-notification-permission", "antiafkplus.notify.patterns");
    }

    private void loadAfkWindowSettings() {
        ConfigurationSection section = config.getConfigurationSection("afk-windows");
        if (section == null) {
            this.timeWindowSettings = TimeWindowSettings.disabled();
            return;
        }

        boolean enabled = section.getBoolean("enabled", false);
        String timezone = section.getString("timezone", "SERVER");
        List<String> ranges = section.getStringList("ranges");
        String behaviorInside = section.getString("behavior-inside-window", "SKIP_ACTIONS");
        String behaviorOutside = section.getString("behavior-outside-window", "DEFAULT");
        long extendSeconds = Math.max(0L, section.getLong("extend-seconds", 900L));
        String bypassPermission = section.getString("bypass-permission", "antiafkplus.window.bypass");

        if (enabled && (ranges == null || ranges.isEmpty())) {
            plugin.getLogger().warning("[AFK Windows] Feature enabled but no ranges were provided. Disabling.");
            enabled = false;
        }

        this.timeWindowSettings = new TimeWindowSettings(
                enabled,
                timezone != null ? timezone.trim() : "SERVER",
                ranges != null ? ranges : Collections.emptyList(),
                behaviorInside != null ? behaviorInside.trim() : "SKIP_ACTIONS",
                behaviorOutside != null ? behaviorOutside.trim() : "DEFAULT",
                extendSeconds,
                bypassPermission != null ? bypassPermission.trim() : "");
    }

    public TimeWindowSettings getTimeWindowSettings() {
        return timeWindowSettings != null ? timeWindowSettings : TimeWindowSettings.disabled();
    }

    private void loadPatternDetectionSettings() {
        // v2.9.4 FIX: Read from new location (modules.pattern-detection.*) first,
        // then fall back to legacy location (pattern-detection-settings) for backward compatibility.
        // Default values updated to v2.9.4 recommended settings.

        ConfigurationSection moduleSection = config.getConfigurationSection("modules.pattern-detection");
        ConfigurationSection legacySection = config.getConfigurationSection("pattern-detection-settings");

        // v3.0 defaults (conservative, in seconds for config — stored internally as ms)
        final double DEFAULT_WATER_CIRCLE_RADIUS = 5.0;
        final int DEFAULT_MIN_SAMPLES = 40;
        final double DEFAULT_CONFINED_SPACE = 12.0;
        final int DEFAULT_ANALYSIS_INTERVAL_SEC = 30;
        final double DEFAULT_REPETITIVE_THRESHOLD = 0.95;
        final int DEFAULT_MAX_VIOLATIONS = 8;
        final double DEFAULT_LARGE_POOL = 25.0;
        final int DEFAULT_MIN_SAMPLES_LARGE_POOL = 30;
        final int DEFAULT_KEYSTROKE_TIMEOUT_SEC = 180;

        // False positive reduction defaults (seconds)
        final int DEFAULT_ACTIVITY_GRACE_PERIOD_SEC = 60;
        final double DEFAULT_LINEAR_THRESHOLD = 0.3;
        final double DEFAULT_MIN_DIRECTION_VARIANCE = 0.15;
        final boolean DEFAULT_LINEAR_EXCLUSION_ENABLED = true;

        if (moduleSection != null) {
            // Primary: Read from modules.pattern-detection.*
            this.waterCircleRadius = moduleSection.getDouble("water-circle-radius", DEFAULT_WATER_CIRCLE_RADIUS);
            this.minSamplesForPattern = moduleSection.getInt("min-samples-for-pattern", DEFAULT_MIN_SAMPLES);
            this.confinedSpaceThreshold = moduleSection.getDouble("confined-space-threshold", DEFAULT_CONFINED_SPACE);

            // v3.0: Read seconds, store as ms. Fall back to legacy ms key for pre-v3.0 configs.
            if (moduleSection.contains("pattern-analysis-interval-seconds")) {
                this.patternAnalysisInterval = moduleSection.getInt("pattern-analysis-interval-seconds", DEFAULT_ANALYSIS_INTERVAL_SEC) * 1000L;
            } else {
                this.patternAnalysisInterval = moduleSection.getLong("pattern-analysis-interval-ms", DEFAULT_ANALYSIS_INTERVAL_SEC * 1000L);
            }

            this.repetitiveMovementThreshold = moduleSection.getDouble("repetitive-movement-threshold", DEFAULT_REPETITIVE_THRESHOLD);
            this.maxPatternViolations = moduleSection.getInt("max-pattern-violations", DEFAULT_MAX_VIOLATIONS);
            this.largePoolThreshold = moduleSection.getDouble("large-pool-threshold", DEFAULT_LARGE_POOL);
            this.minSamplesForLargePool = moduleSection.getInt("min-samples-for-large-pool", DEFAULT_MIN_SAMPLES_LARGE_POOL);

            if (moduleSection.contains("keystroke-timeout-seconds")) {
                this.keystrokeTimeoutMs = moduleSection.getInt("keystroke-timeout-seconds", DEFAULT_KEYSTROKE_TIMEOUT_SEC) * 1000L;
            } else {
                this.keystrokeTimeoutMs = moduleSection.getLong("keystroke-timeout-ms", DEFAULT_KEYSTROKE_TIMEOUT_SEC * 1000L);
            }

            // False positive reduction settings
            if (moduleSection.contains("activity-grace-period-seconds")) {
                this.activityGracePeriodMs = moduleSection.getInt("activity-grace-period-seconds", DEFAULT_ACTIVITY_GRACE_PERIOD_SEC) * 1000L;
            } else {
                this.activityGracePeriodMs = moduleSection.getLong("activity-grace-period-ms", DEFAULT_ACTIVITY_GRACE_PERIOD_SEC * 1000L);
            }
            this.linearMovementThreshold = moduleSection.getDouble("linear-movement-threshold", DEFAULT_LINEAR_THRESHOLD);
            this.minDirectionVariance = moduleSection.getDouble("min-direction-variance", DEFAULT_MIN_DIRECTION_VARIANCE);
            this.linearMovementExclusionEnabled = moduleSection.getBoolean("linear-movement-exclusion", DEFAULT_LINEAR_EXCLUSION_ENABLED);

            if (debugEnabled) {
                plugin.getLogger().info("[Config] Pattern detection settings loaded from modules.pattern-detection (v2.9.4)");
                plugin.getLogger().info("[Config] max-pattern-violations = " + this.maxPatternViolations);
                plugin.getLogger().info("[Config] linear-movement-exclusion = " + this.linearMovementExclusionEnabled);
                plugin.getLogger().info("[Config] activity-grace-period-ms = " + this.activityGracePeriodMs);
            }
        } else if (legacySection != null) {
            // Fallback: Read from pattern-detection-settings (legacy pre-v3.0 configs)
            this.waterCircleRadius = legacySection.getDouble("water-circle-radius", DEFAULT_WATER_CIRCLE_RADIUS);
            this.minSamplesForPattern = legacySection.getInt("min-samples-for-pattern", DEFAULT_MIN_SAMPLES);
            this.confinedSpaceThreshold = legacySection.getDouble("confined-space-threshold", DEFAULT_CONFINED_SPACE);
            this.patternAnalysisInterval = legacySection.getLong("pattern-analysis-interval-ms", DEFAULT_ANALYSIS_INTERVAL_SEC * 1000L);
            this.repetitiveMovementThreshold = legacySection.getDouble("repetitive-movement-threshold", DEFAULT_REPETITIVE_THRESHOLD);
            this.maxPatternViolations = legacySection.getInt("max-pattern-violations", DEFAULT_MAX_VIOLATIONS);
            this.largePoolThreshold = legacySection.getDouble("large-pool-threshold", DEFAULT_LARGE_POOL);
            this.minSamplesForLargePool = legacySection.getInt("min-samples-for-large-pool", DEFAULT_MIN_SAMPLES_LARGE_POOL);
            this.keystrokeTimeoutMs = legacySection.getLong("keystroke-timeout-ms", DEFAULT_KEYSTROKE_TIMEOUT_SEC * 1000L);

            this.activityGracePeriodMs = DEFAULT_ACTIVITY_GRACE_PERIOD_SEC * 1000L;
            this.linearMovementThreshold = DEFAULT_LINEAR_THRESHOLD;
            this.minDirectionVariance = DEFAULT_MIN_DIRECTION_VARIANCE;
            this.linearMovementExclusionEnabled = DEFAULT_LINEAR_EXCLUSION_ENABLED;

            plugin.getLogger().warning("[Config] Using legacy pattern-detection-settings section. " +
                    "Please migrate to modules.pattern-detection for v3.0.");
        } else {
            // No configuration found: use conservative defaults
            this.waterCircleRadius = DEFAULT_WATER_CIRCLE_RADIUS;
            this.minSamplesForPattern = DEFAULT_MIN_SAMPLES;
            this.confinedSpaceThreshold = DEFAULT_CONFINED_SPACE;
            this.patternAnalysisInterval = DEFAULT_ANALYSIS_INTERVAL_SEC * 1000L;
            this.repetitiveMovementThreshold = DEFAULT_REPETITIVE_THRESHOLD;
            this.maxPatternViolations = DEFAULT_MAX_VIOLATIONS;
            this.largePoolThreshold = DEFAULT_LARGE_POOL;
            this.minSamplesForLargePool = DEFAULT_MIN_SAMPLES_LARGE_POOL;
            this.keystrokeTimeoutMs = DEFAULT_KEYSTROKE_TIMEOUT_SEC * 1000L;

            this.activityGracePeriodMs = DEFAULT_ACTIVITY_GRACE_PERIOD_SEC * 1000L;
            this.linearMovementThreshold = DEFAULT_LINEAR_THRESHOLD;
            this.minDirectionVariance = DEFAULT_MIN_DIRECTION_VARIANCE;
            this.linearMovementExclusionEnabled = DEFAULT_LINEAR_EXCLUSION_ENABLED;

            if (debugEnabled) {
                plugin.getLogger().info("[Config] Using default pattern detection settings (v2.9.4 conservative defaults)");
            }
        }
    }

    private void loadMovementDetectionSettings() {
        ConfigurationSection movementSection = config.getConfigurationSection("movement-detection-settings");
        if (movementSection != null) {
            this.microMovementThreshold = movementSection.getDouble("micro-movement-threshold", 0.1);
            this.headRotationThreshold = movementSection.getDouble("head-rotation-threshold", 5.0);
            this.jumpSpamThreshold = movementSection.getLong("jump-spam-threshold-ms", 1000L);
            this.maxJumpsPerPeriod = movementSection.getInt("max-jumps-per-period", 10);
            this.jumpResetPeriod = movementSection.getLong("jump-reset-period-ms", 30000L);
            this.mobPushMinEntities = sanitizeMobPushMinEntities(movementSection.getInt("mob-push-min-entities", 3));
        } else {
            // Set defaults
            this.microMovementThreshold = 0.1;
            this.headRotationThreshold = 5.0;
            this.jumpSpamThreshold = 1000L;
            this.maxJumpsPerPeriod = 10;
            this.jumpResetPeriod = 30000L;
            this.mobPushMinEntities = 3;
        }
    }

    /**
     * 0 or less disables mob push detection. A single mob is too weak a signal (a pet or a
     * passing animal), so positive values below 2 are raised to 2.
     */
    private int sanitizeMobPushMinEntities(int value) {
        if (value <= 0) {
            return 0;
        }
        if (value < 2) {
            plugin.getLogger().warning("movement-detection-settings.mob-push-min-entities must be 0 (off) or at least 2. Using 2.");
            return 2;
        }
        return value;
    }

    private void loadActivityScoringSettings() {
        ConfigurationSection scoringSection = config.getConfigurationSection("activity-scoring-weights");
        if (scoringSection != null) {
            this.movementWeight = scoringSection.getDouble("movement", 1.0);
            this.headRotationWeight = scoringSection.getDouble("head-rotation", 1.5);
            this.jumpWeight = scoringSection.getDouble("jump", 0.8);
            this.commandWeight = scoringSection.getDouble("command", 2.0);
        } else {
            // Set defaults
            this.movementWeight = 1.0;
            this.headRotationWeight = 1.5;
            this.jumpWeight = 0.8;
            this.commandWeight = 2.0;
        }
    }

    private void loadAutoclickSettings() {
        // v3.0: Read from module config (consolidated from legacy root keys)
        ConfigurationSection section = config.getConfigurationSection("modules.autoclick-detection");
        if (section != null) {
            this.autoclickClickWindowMs = section.getInt("click-window-ms", 5000);
            this.autoclickClickThreshold = section.getInt("click-threshold", 20);
            this.autoclickMinIdleTimeMs = section.getLong("min-idle-time-ms", 60000L);
            this.autoclickAction = section.getString("action", "LOG").toUpperCase();
        } else {
            // Fallback to legacy root keys for backward compatibility with pre-v3.0 configs
            this.autoclickClickWindowMs = config.getInt("autoclick-detection-settings.click-window-ms", 5000);
            this.autoclickClickThreshold = config.getInt("autoclick-detection-settings.click-threshold", 20);
            this.autoclickMinIdleTimeMs = config.getLong("autoclick-detection-settings.min-idle-time-ms", 60000L);
            this.autoclickAction = config.getString("autoclick-detection-settings.action", "LOG").toUpperCase();
        }
    }

    private void loadEventSystemSettings() {
        ConfigurationSection eventSection = config.getConfigurationSection("event-system");
        if (eventSection != null) {
            this.enableAFKStateChangeEvents = eventSection.getBoolean("afk-state-change-events", true);
            this.enableAFKWarningEvents = eventSection.getBoolean("afk-warning-events", true);
            this.enableAFKKickEvents = eventSection.getBoolean("afk-kick-events", true);
            this.enablePatternDetectionEvents = eventSection.getBoolean("pattern-detection-events", true);
        } else {
            // Set defaults
            this.enableAFKStateChangeEvents = true;
            this.enableAFKWarningEvents = true;
            this.enableAFKKickEvents = true;
            this.enablePatternDetectionEvents = true;
        }
    }

    private void loadAFKTimingSettings() {
        this.afkWarningTimes = config.getIntegerList("afk-warnings");
        if (this.afkWarningTimes == null) {
            this.afkWarningTimes = new ArrayList<>();
        }

        // Permission-based AFK times.
        //
        // Bukkit/Spigot ALWAYS expands dotted keys into nested sections when a config
        // loads: "antiafkplus.time.vip" becomes antiafkplus -> time -> vip, even when
        // the key is quoted in config.yml. A hand-written nested layout therefore
        // produces the exact same structure:
        //     permission-times:
        //       antiafkplus:
        //         time:
        //           vip: 120
        //
        // Reading with getKeys(false) only saw the top-level "antiafkplus" node, which
        // is not a real permission, so EVERY player fell back to default-afk-time and
        // permission-times never took effect. We now read the section deeply
        // (getKeys(true)) and keep only the numeric leaf nodes, rebuilding the full
        // dotted permission node (e.g. "antiafkplus.time.vip") from the path.
        this.permissionTimes = new HashMap<>();
        ConfigurationSection permTimesSection = config.getConfigurationSection("permission-times");
        if (permTimesSection != null) {
            for (String key : permTimesSection.getKeys(true)) {
                if (key == null || key.trim().isEmpty()) {
                    continue;
                }
                // Skip intermediate nodes (e.g. "antiafkplus", "antiafkplus.time").
                if (permTimesSection.isConfigurationSection(key)) {
                    continue;
                }
                // Only accept numeric leaves; ignore stray strings/booleans.
                if (!permTimesSection.isInt(key) && !permTimesSection.isLong(key) && !permTimesSection.isDouble(key)) {
                    continue;
                }
                int time = permTimesSection.getInt(key, this.defaultAfkTime);
                if (time > 0) {
                    this.permissionTimes.put(key.trim(), time);
                }
            }
        }
    }

    private void loadWorldSettings() {
        List<String> enabled = config.getStringList("enabled-worlds");
        List<String> disabled = config.getStringList("disabled-worlds");
        this.enabledWorlds = enabled != null ? new ArrayList<>(enabled) : new ArrayList<>();
        this.disabledWorlds = disabled != null ? new ArrayList<>(disabled) : new ArrayList<>();
    }

    /**
     * Loads messages from the LocalizationManager (language files).
     * v3.0: messages.yml has been removed. All messages come from languages/*.yml.
     */
    public void loadMessages() {
        // v3.0: Messages are loaded by LocalizationManager from language files.
        // Pre-load the cached message fields from the default language for backward compatibility.
        String lang = plugin.getConfig().getString("internationalization.default-language", "en");

        this.messagePlayerNowAFK = getLangMessage(lang, "player-now-afk", "&e{player} is now AFK.");
        this.messagePlayerNoLongerAFK = getLangMessage(lang, "player-no-longer-afk", "&a{player} is no longer AFK.");
        this.messageKickWarning = getLangMessage(lang, "kick-warning", "&cYou will be kicked in {seconds}s for being AFK!");
        this.messageKicked = getLangMessage(lang, "kicked-for-afk", "&cYou have been kicked for being AFK.");
        this.messageVoluntaryAFKLimit = getLangMessage(lang, "afk-voluntary-time-limit", "&cYou have been removed from AFK mode due to time limit.");
        this.messageAlreadyAFK = getLangMessage(lang, "already-afk", "&eYou are already AFK.");
        this.messageAutoclickSetAfk = getLangMessage(lang, "autoclick-detected-set-afk", "&cSuspicious clicking detected. You have been set to AFK.");
        this.messageAutoclickKickReason = getLangMessage(lang, "autoclick-detected-kick-reason", "&cKicked for suspicious clicking activity (autoclick).");
        this.messagePatternDetected = getLangMessage(lang, "pattern-detected", "&c[AntiAFK] Suspicious movement pattern detected: {pattern}");
        this.messageSuspiciousActivity = getLangMessage(lang, "suspicious-activity", "&e[AntiAFK] Suspicious activity detected. Please move normally.");
        this.messageEnhancedDetectionWarning = getLangMessage(lang, "enhanced-detection-warning", "&6[AntiAFK] Enhanced detection system is monitoring your activity.");
        this.messageAfkWindowActive = getLangMessage(lang, "afk-window-active", "&aAFK protection is active until {time}.");
    }

    /**
     * Gets a message from the LocalizationManager using the server's default language.
     */
    private String getLangMessage(String langCode, String key, String defaultValue) {
        if (plugin.getLocalizationManager() != null) {
            String msg = plugin.getLocalizationManager().getMessage(langCode, key);
            if (msg != null && !msg.startsWith("[") && !msg.endsWith("]")) {
                return msg; // Valid message from language file
            }
        }
        return colorize(defaultValue);
    }

    @SuppressWarnings("deprecation")
    private String colorize(String text) {
        if (text == null) return "";
        // Process hex colors (&#RRGGBB, {#RRGGBB}, #RRGGBB)
        java.util.regex.Pattern hexPattern = java.util.regex.Pattern.compile("[&{]?#([0-9a-fA-F]{6})}?");
        java.util.regex.Matcher matcher = hexPattern.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder replacement = new StringBuilder("§x");
            for (char c : hex.toCharArray()) {
                replacement.append('§').append(c);
            }
            matcher.appendReplacement(result, replacement.toString());
        }
        matcher.appendTail(result);
        return ChatColor.translateAlternateColorCodes('&', result.toString());
    }

    /**
     * Gets a message by key from the server's default language file.
     * This is the primary message retrieval method used throughout the plugin.
     */
    @SuppressWarnings("deprecation")
    public String getMessage(String key, String defaultValue) {
        if (plugin.getLocalizationManager() != null) {
            String lang = plugin.getConfig().getString("internationalization.default-language", "en");
            String msg = plugin.getLocalizationManager().getMessage(lang, key);
            if (msg != null && !msg.startsWith("[") && !msg.endsWith("]")) {
                return msg;
            }
        }
        return colorize(defaultValue);
    }

    /**
     * Gets a message by full path key from the server's default language file.
     * Strips the "messages." prefix if present for compatibility.
     */
    @SuppressWarnings("deprecation")
    public String getMessageByFullPath(String fullPath, String defaultValue) {
        // Strip "messages." prefix for language file lookup
        String key = fullPath.startsWith("messages.") ? fullPath.substring(9) : fullPath;
        return getMessage(key, defaultValue);
    }

    // --- Standard getters for loaded configuration values ---

    public int getDefaultAfkTime() {
        return defaultAfkTime;
    }

    public int getAfkCheckIntervalSeconds() {
        return afkCheckIntervalSeconds;
    }

    public int getMaxVoluntaryAfkTimeSeconds() {
        return maxVoluntaryAfkTimeSeconds;
    }

    public boolean isDebugEnabled() {
        return debugEnabled;
    }

    public boolean isBlockPickupWhileAFK() {
        return blockPickupWhileAFK;
    }

    public boolean isAutoclickDetectionEnabled() {
        return autoclickDetectionEnabled;
    }

    public boolean shouldBroadcastAFKStateChanges() {
        return broadcastAfkStateChanges;
    }

    /**
     * Whether {@code /afk} shows the large on-screen title/subtitle.
     *
     * <p>Config key {@code afk-command-titles}, default {@code true}. Independent of
     * {@link #shouldBroadcastAFKStateChanges()}, which only governs the chat broadcast, so a server
     * can keep one and drop the other.</p>
     */
    public boolean isAfkCommandTitlesEnabled() {
        return afkCommandTitlesEnabled;
    }

    /**
     * Whether a title/subtitle is shown to a player when the plugin marks them AFK (inactivity,
     * pattern detection, AFK action, exempt world, region). Players using {@code /afk} get the
     * {@code afk-command-titles} titles instead.
     *
     * <p>Config key {@code auto-afk-titles}, default {@code false}.</p>
     */
    public boolean isAutoAfkTitlesEnabled() {
        return autoAfkTitlesEnabled;
    }

    /**
     * Whether AFK players are left out of the sleeping-player count used to skip the night.
     *
     * <p>Config key {@code ignore-afk-players-for-sleep}, default {@code false}.</p>
     */
    public boolean isAfkIgnoredForSleep() {
        return afkIgnoredForSleep;
    }

    /**
     * Whether AFK state changes (enter, exit, warnings) are written to the console.
     *
     * <p>Config key {@code log-afk-state-changes}, default {@code true}. When false these lines
     * are still written while {@code debug} is enabled. AFK kicks are always logged.</p>
     */
    public boolean shouldLogAFKStateChanges() {
        return logAfkStateChanges;
    }

    public String getListCommandPermission() {
        return listCommandPermission;
    }

    public List<Integer> getAfkWarningTimes() {
        return Collections.unmodifiableList(afkWarningTimes);
    }

    public Map<String, Integer> getPermissionTimes() {
        return Collections.unmodifiableMap(permissionTimes);
    }

    public List<String> getEnabledWorlds() {
        return Collections.unmodifiableList(enabledWorlds);
    }

    public List<String> getDisabledWorlds() {
        return Collections.unmodifiableList(disabledWorlds);
    }

    public String getMessageAfkWindowActive() {
        return messageAfkWindowActive;
    }

    public synchronized void setWorldDetectionEnabled(String worldName, boolean enabled) {
        if (worldName == null || worldName.trim().isEmpty()) {
            return;
        }

        String normalized = worldName.trim();
        if (enabled) {
            if (!enabledWorlds.contains(normalized)) {
                enabledWorlds.add(normalized);
            }
            disabledWorlds.remove(normalized);
        } else {
            if (!disabledWorlds.contains(normalized)) {
                disabledWorlds.add(normalized);
            }
            enabledWorlds.remove(normalized);
        }

        config.set("enabled-worlds", enabledWorlds);
        config.set("disabled-worlds", disabledWorlds);
        plugin.saveConfig();
        loadWorldSettings();
    }

    // --- Detection getters ---

    public boolean isPatternDetectionModuleEnabled() {
        return patternDetectionModuleEnabled;
    }

    public boolean isLargePoolDetectionEnabled() {
        return largePoolDetectionEnabled;
    }

    public boolean isKeystrokeTimeoutDetectionEnabled() {
        return keystrokeTimeoutDetectionEnabled;
    }

    // --- Pattern detection getters ---

    public double getWaterCircleRadius() {
        return waterCircleRadius;
    }

    public int getMinSamplesForPattern() {
        return minSamplesForPattern;
    }

    public double getConfinedSpaceThreshold() {
        return confinedSpaceThreshold;
    }

    public long getPatternAnalysisInterval() {
        return patternAnalysisInterval;
    }

    public double getRepetitiveMovementThreshold() {
        return repetitiveMovementThreshold;
    }

    public int getMaxPatternViolations() {
        return maxPatternViolations;
    }

    public double getLargePoolThreshold() {
        return largePoolThreshold;
    }

    public int getMinSamplesForLargePool() {
        return minSamplesForLargePool;
    }

    public long getKeystrokeTimeoutMs() {
        return keystrokeTimeoutMs;
    }

    // --- v2.9.4 NEW: False positive reduction getters ---

    /**
     * Gets the activity grace period in milliseconds.
     * After active gameplay (commands, jumps, head rotation), pattern detection
     * is skipped for this duration to prevent false positives.
     * Default: 60000 (1 minute)
     */
    public long getActivityGracePeriodMs() {
        return activityGracePeriodMs;
    }

    /**
     * Gets the linear movement threshold (direction variance).
     * Movement with direction variance below this threshold is considered "linear"
     * (running straight) and excluded from pattern detection.
     * Default: 0.3
     */
    public double getLinearMovementThreshold() {
        return linearMovementThreshold;
    }

    /**
     * Gets the minimum direction variance required for repetitive pattern detection.
     * Movement must have at least this much variance to be considered for
     * repetitive pattern detection. Prevents flagging straight-line movement.
     * Default: 0.15
     */
    public double getMinDirectionVariance() {
        return minDirectionVariance;
    }

    /**
     * Checks if linear movement exclusion is enabled.
     * When enabled, players running in a straight line won't be flagged for
     * repetitive movement patterns.
     * Default: true
     */
    public boolean isLinearMovementExclusionEnabled() {
        return linearMovementExclusionEnabled;
    }

    // --- v2.9.4 NEW: Pattern detection notification getters ---

    /**
     * Whether to send notifications to players when a pattern is first detected.
     * Default: false (silent to avoid spam)
     */
    public boolean shouldNotifyPlayerOnPatternDetection() {
        return notifyPlayerOnDetection;
    }

    /**
     * Whether to send notifications to players only when max violations are
     * reached.
     * Default: false (completely silent)
     */
    public boolean shouldNotifyPlayerOnViolation() {
        return notifyPlayerOnViolation;
    }

    /**
     * Whether to send notifications to players when AFK action is executed.
     * Default: false (action happens silently)
     */
    public boolean shouldNotifyPlayerOnAction() {
        return notifyPlayerOnAction;
    }

    /**
     * Whether to send pattern detection alerts to admins/staff.
     * Admins must have the permission returned by getAdminNotificationPermission().
     * Default: true (admins can monitor suspicious activity)
     */
    public boolean shouldSendPatternAlertsToAdmins() {
        return sendPatternAlertsToAdmins;
    }

    /**
     * Gets the permission required for admins to receive pattern detection alerts.
     * Default: "antiafkplus.notify.patterns"
     */
    public String getAdminNotificationPermission() {
        return adminNotificationPermission;
    }

    // --- Movement detection getters ---

    public double getMicroMovementThreshold() {
        return microMovementThreshold;
    }

    public double getHeadRotationThreshold() {
        return headRotationThreshold;
    }

    public long getJumpSpamThreshold() {
        return jumpSpamThreshold;
    }

    public int getMaxJumpsPerPeriod() {
        return maxJumpsPerPeriod;
    }

    public long getJumpResetPeriod() {
        return jumpResetPeriod;
    }

    /** Minimum mobs touching a player for their pushes to be ignored as activity; 0 = off. */
    public int getMobPushMinEntities() {
        return mobPushMinEntities;
    }

    // --- Activity scoring getters ---

    public double getMovementWeight() {
        return movementWeight;
    }

    public double getHeadRotationWeight() {
        return headRotationWeight;
    }

    public double getJumpWeight() {
        return jumpWeight;
    }

    public double getCommandWeight() {
        return commandWeight;
    }

    // --- Autoclicker getters ---

    public int getAutoclickClickWindowMs() {
        return autoclickClickWindowMs;
    }

    public int getAutoclickClickThreshold() {
        return autoclickClickThreshold;
    }

    public long getAutoclickMinIdleTimeMs() {
        return autoclickMinIdleTimeMs;
    }

    public String getAutoclickAction() {
        return autoclickAction;
    }

    // --- Event system getters ---

    public boolean isAFKStateChangeEventsEnabled() {
        return enableAFKStateChangeEvents;
    }

    public boolean isAFKWarningEventsEnabled() {
        return enableAFKWarningEvents;
    }

    public boolean isAFKKickEventsEnabled() {
        return enableAFKKickEvents;
    }

    public boolean isPatternDetectionEventsEnabled() {
        return enablePatternDetectionEvents;
    }

    // --- Standard message getters ---

    public String getMessagePlayerNowAFK() {
        return messagePlayerNowAFK;
    }

    public String getMessagePlayerNoLongerAFK() {
        return messagePlayerNoLongerAFK;
    }

    public String getMessageKickWarning() {
        return messageKickWarning;
    }

    public String getMessageKicked() {
        return messageKicked;
    }

    public String getMessageVoluntaryAFKLimit() {
        return messageVoluntaryAFKLimit;
    }

    public String getMessageAlreadyAFK() {
        return messageAlreadyAFK;
    }

    // --- Autoclicker message getters ---

    public String getMessageAutoclickSetAfk() {
        return messageAutoclickSetAfk;
    }

    public String getMessageAutoclickKickReason() {
        return messageAutoclickKickReason;
    }

    // --- Enhanced v2.0 message getters ---

    public String getMessagePatternDetected() {
        return messagePatternDetected;
    }

    public String getMessageSuspiciousActivity() {
        return messageSuspiciousActivity;
    }

    public String getMessageEnhancedDetectionWarning() {
        return messageEnhancedDetectionWarning;
    }

    /**
     * Validates the current configuration and logs any issues.
     * 
     * @return true if configuration is valid, false if there are critical issues
     */
    public boolean validateConfiguration() {
        boolean isValid = true;

        // Validate timing settings
        if (defaultAfkTime <= 0) {
            plugin.getLogger().severe("default-afk-time must be greater than 0!");
            isValid = false;
        }

        if (afkCheckIntervalSeconds <= 0) {
            plugin.getLogger().severe("afk-check-interval-seconds must be greater than 0!");
            isValid = false;
        }

        // Validate global afk-action
        validateActionBlock("afk-action.type", config.getString("afk-action.type", "KICK"),
                "afk-action", "teleport-location", "command", "gamemode");

        // Validate staged (incremental) afk-action.stages entries
        validateActionStages();

        // Validate zone-management configuration
        if (config.getBoolean("zone-management.enabled", false)) {
            var zonesSection = config.getConfigurationSection("zone-management.zones");
            if (zonesSection != null) {
                for (String zoneName : zonesSection.getKeys(false)) {
                    String base = "zone-management.zones." + zoneName;
                    // Zones without an explicit kick-action are pure "AFK allowed" zones
                    // (e.g. the default afk-pool). Do not validate an action they never use.
                    if (!config.contains(base + ".kick-action")) {
                        continue;
                    }
                    validateActionBlock(base + ".kick-action", config.getString(base + ".kick-action", "KICK"),
                            base, "teleport-location", "command", "gamemode");
                }
            }
        }

        // Validate pattern detection settings
        if (patternDetectionModuleEnabled) {
            if (waterCircleRadius <= 0) {
                plugin.getLogger().warning("water-circle-radius should be greater than 0 for effective detection.");
            }
            if (minSamplesForPattern < 5) {
                plugin.getLogger().warning("min-samples-for-pattern should be at least 5 for reliable detection.");
            }
        }

        // Validate movement thresholds
        if (microMovementThreshold < 0) {
            plugin.getLogger().warning("micro-movement-threshold should not be negative.");
        }

        if (patternDetectionModuleEnabled) {
            plugin.getLogger().info("Pattern Detection module is ENABLED.");
        }

        return isValid;
    }

    /**
     * Validates a single action declaration (global, staged or zone-scoped).
     *
     * <p>Only logs; never mutates configuration. Checks that the type is recognised and that the
     * companion field the chosen type depends on is actually present.</p>
     *
     * @param typePath        full config path of the type key, used in log messages
     * @param rawAction       the raw configured value
     * @param dataBasePath    config path that holds the companion fields
     * @param teleportKey     key name holding the teleport destination
     * @param commandKey      key name holding the console command
     * @param gamemodeKey     key name holding the gamemode
     */
    private void validateActionBlock(String typePath, String rawAction, String dataBasePath,
                                    String teleportKey, String commandKey, String gamemodeKey) {
        if (rawAction == null || rawAction.trim().isEmpty()) {
            return;
        }
        String normalized = rawAction.trim().toUpperCase();

        if (!VALID_AFK_ACTIONS.contains(normalized)) {
            plugin.getLogger().warning("Unknown " + typePath + ": '" + rawAction
                    + "'. Valid values: " + VALID_AFK_ACTIONS_DISPLAY + ". Defaulting to KICK.");
            return;
        }

        switch (normalized) {
            case "TELEPORT" -> {
                String loc = config.getString(dataBasePath + "." + teleportKey, "");
                if (loc == null || loc.trim().isEmpty()) {
                    plugin.getLogger().warning(typePath + " is TELEPORT but " + dataBasePath + "."
                            + teleportKey + " is empty! Players will be teleported to world spawn. "
                            + "Set a location like: \"world,100,64,200\"");
                }
            }
            case "COMMAND" -> {
                String cmd = config.getString(dataBasePath + "." + commandKey, "");
                boolean hasList = !config.getStringList(dataBasePath + ".commands").isEmpty();
                if ((cmd == null || cmd.trim().isEmpty()) && !hasList) {
                    plugin.getLogger().warning(typePath + " is COMMAND but " + dataBasePath + "."
                            + commandKey + " is empty! No command will be executed. "
                            + "Set a command like: \"spawn {player}\"");
                }
            }
            case "GAMEMODE" -> {
                String gm = config.getString(dataBasePath + "." + gamemodeKey, "");
                if (gm == null || gm.trim().isEmpty()) {
                    plugin.getLogger().warning(typePath + " is GAMEMODE but " + dataBasePath + "."
                            + gamemodeKey + " is empty! Defaulting to SPECTATOR.");
                } else {
                    try {
                        org.bukkit.GameMode.valueOf(gm.trim().toUpperCase());
                    } catch (IllegalArgumentException e) {
                        plugin.getLogger().warning("Invalid gamemode '" + gm + "' at " + dataBasePath + "."
                                + gamemodeKey + "! Valid values: SURVIVAL, CREATIVE, ADVENTURE, SPECTATOR.");
                    }
                }
            }
            case "TRANSFER_SERVER", "TRANSFER" -> {
                String server = config.getString(dataBasePath + ".transfer-server",
                        config.getString(dataBasePath + ".server",
                                config.getString("server-transfer.target-server", "")));
                if (server == null || server.trim().isEmpty()) {
                    plugin.getLogger().warning(typePath + " is TRANSFER_SERVER but no target server is set! "
                            + "Set " + dataBasePath + ".server or server-transfer.target-server.");
                }
            }
            default -> { /* KICK / MARK_AFK_ONLY / MARK / NONE need no companion field */ }
        }
    }

    /**
     * Validates the optional staged action list ({@code afk-action.stages}).
     *
     * <p>Each entry must declare a positive {@code after-seconds}. Entries are expected to be
     * strictly increasing; duplicates or non-monotonic values are reported because the runtime
     * sorts them and would otherwise silently change the operator's intended order.</p>
     */
    private void validateActionStages() {
        List<?> rawStages = config.getList("afk-action.stages");
        if (rawStages == null || rawStages.isEmpty()) {
            // Flag settings that only mean something together with a stage list, so operators do
            // not sit waiting on a timeline that was never defined.
            if (config.contains("afk-action.stage-settings")
                    && !config.getBoolean("afk-action.stage-settings.independent-timing", true)) {
                plugin.getLogger().warning("afk-action.stage-settings is configured but "
                        + "afk-action.stages is empty, so it has no effect.");
            }
            return;
        }

        int index = 0;
        int previousAfter = Integer.MIN_VALUE;
        for (Object raw : rawStages) {
            index++;
            String label = "afk-action.stages[" + index + "]";

            Map<?, ?> stage = toStageMap(raw);
            if (stage == null) {
                plugin.getLogger().warning(label + " is not a valid stage definition and will be ignored. "
                        + "Each stage must be a YAML mapping with at least 'after-seconds' plus one of "
                        + "'type', 'message' or 'command'.");
                continue;
            }

            Object afterRaw = stage.containsKey("after-seconds") ? stage.get("after-seconds")
                    : stage.get("executeAfter");
            int after = afterRaw instanceof Number number ? number.intValue() : -1;
            if (after <= 0) {
                plugin.getLogger().warning(label + " has a missing or invalid 'after-seconds' value "
                        + "(must be a positive number of seconds). This stage will be ignored.");
                continue;
            }
            if (after <= previousAfter) {
                plugin.getLogger().warning(label + " has after-seconds=" + after
                        + " which is not greater than the previous stage (" + previousAfter
                        + "). Stages are executed in ascending time order regardless of list order.");
            }
            previousAfter = Math.max(previousAfter, after);

            // Per-stage countdown values must sit strictly inside this stage's own window,
            // otherwise the warning would be due before the previous stage even ran.
            Object warningsRaw = stage.get("warnings");
            if (warningsRaw != null) {
                if (!(warningsRaw instanceof List<?> warningList)) {
                    plugin.getLogger().warning(label + ".warnings must be a list of seconds, "
                            + "for example: warnings: [60, 30, 10]");
                } else {
                    for (Object entry : warningList) {
                        if (!(entry instanceof Number warnNumber)) {
                            plugin.getLogger().warning(label + ".warnings contains a non-numeric value '"
                                    + entry + "', which will be ignored.");
                            continue;
                        }
                        int seconds = warnNumber.intValue();
                        if (seconds <= 0 || seconds >= after) {
                            plugin.getLogger().warning(label + ".warnings value " + seconds
                                    + " is outside this stage's window (must be > 0 and < after-seconds="
                                    + after + ") and will be ignored.");
                        }
                    }
                }
            }

            // Optional permission gate. "!node" is the negated form.
            Object permissionRaw = stage.get("permission");
            if (permissionRaw != null) {
                String permission = permissionRaw.toString().trim();
                String node = permission.startsWith("!") ? permission.substring(1).trim() : permission;
                if (node.isEmpty()) {
                    plugin.getLogger().warning(label + ".permission is blank"
                            + (permission.startsWith("!") ? " after the '!' prefix" : "")
                            + " and will be ignored, so the stage applies to everyone.");
                } else if (node.contains(" ")) {
                    plugin.getLogger().warning(label + ".permission '" + permission
                            + "' contains a space; permission nodes never do, so this will match nobody.");
                }
            }

            Object typeRaw = stage.get("type");
            String type = typeRaw != null ? typeRaw.toString().trim().toUpperCase() : "";
            boolean hasMessage = stage.get("message") != null;
            boolean hasCommands = stage.get("command") != null || stage.get("commands") != null;
            boolean hasWarnings = warningsRaw != null;

            if (type.isEmpty()) {
                // A stage with only a message/command/countdown and no type is valid: it is a pure
                // notification stage and behaves as NONE.
                if (!hasMessage && !hasCommands && !hasWarnings) {
                    plugin.getLogger().warning(label
                            + " has no 'type', 'message', 'command' or 'warnings' and does nothing.");
                }
                continue;
            }

            if (!VALID_AFK_ACTIONS.contains(type)) {
                plugin.getLogger().warning("Unknown " + label + ".type: '" + typeRaw
                        + "'. Valid values: " + VALID_AFK_ACTIONS_DISPLAY + ". This stage will be ignored.");
                continue;
            }

            switch (type) {
                case "TELEPORT" -> {
                    Object loc = stage.get("teleport-location");
                    if (loc == null || loc.toString().trim().isEmpty()) {
                        plugin.getLogger().warning(label + " is TELEPORT but has no 'teleport-location'. "
                                + "Players will be teleported to world spawn.");
                    }
                }
                case "COMMAND" -> {
                    if (!hasCommands) {
                        plugin.getLogger().warning(label + " is COMMAND but has no 'command' or 'commands'. "
                                + "Nothing will be executed.");
                    }
                }
                case "GAMEMODE" -> {
                    Object gm = stage.get("gamemode");
                    if (gm == null || gm.toString().trim().isEmpty()) {
                        plugin.getLogger().warning(label + " is GAMEMODE but has no 'gamemode'. "
                                + "Defaulting to SPECTATOR.");
                    } else {
                        try {
                            org.bukkit.GameMode.valueOf(gm.toString().trim().toUpperCase());
                        } catch (IllegalArgumentException e) {
                            plugin.getLogger().warning(label + " has invalid gamemode '" + gm
                                    + "'. Valid values: SURVIVAL, CREATIVE, ADVENTURE, SPECTATOR.");
                        }
                    }
                }
                case "TRANSFER_SERVER", "TRANSFER" -> {
                    Object server = stage.get("server") != null ? stage.get("server") : stage.get("transfer-server");
                    if (server == null || server.toString().trim().isEmpty()) {
                        String fallback = config.getString("server-transfer.target-server", "");
                        if (fallback == null || fallback.trim().isEmpty()) {
                            plugin.getLogger().warning(label + " is TRANSFER_SERVER but has no 'server' "
                                    + "and server-transfer.target-server is empty.");
                        }
                    }
                }
                default -> { /* no companion field required */ }
            }
        }
    }

    /**
     * Normalizes a raw YAML list entry into a map.
     *
     * <p>SnakeYAML hands back {@link Map} for inline mappings, while Bukkit may hand back a
     * {@link ConfigurationSection} depending on how the list was written. Both are supported so
     * operators are not forced into one YAML style.</p>
     *
     * @return the stage as a map, or {@code null} when the entry is not a mapping at all
     */
    private Map<?, ?> toStageMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        if (raw instanceof ConfigurationSection section) {
            return section.getValues(false);
        }
        return null;
    }

    /**
     * Reloads all configuration values and validates them.
     */
    public void reloadConfiguration() {
        loadConfigValues();

        // Reload the language files BEFORE caching messages.
        //
        // loadMessages() copies strings out of the LocalizationManager into fields
        // (messagePlayerNowAFK, messageKicked, ...). Until v3.3 this ran first and the
        // localization reload came afterwards, so those fields were populated from the language
        // data loaded at the PREVIOUS reload: after editing a language file you had to run
        // /afkplus reload twice (or restart) before chat messages changed, while placeholders --
        // which read the LocalizationManager live -- updated after the first reload. That
        // inconsistency is exactly what made language edits look like they were being ignored.
        if (plugin.getLocalizationManager() != null) {
            plugin.getLocalizationManager().reload();
        }

        loadMessages();
        validateConfiguration();
        // Push the refreshed debug flag into the plugin's cached field. Without this the
        // plugin-level field keeps the value read at startup, which desynchronized
        // plugin.isDebugEnabled() (GUI item, public API, plugin.debug()) from the real config.
        plugin.refreshDebugState();
        plugin.rebuildTimeWindowService();
        // Reload module states from updated config
        if (plugin.getModuleManager() != null) {
            plugin.getModuleManager().reloadModuleStates();
        }
        if (plugin.getAfkManager() != null) {
            plugin.getAfkManager().handleConfigReload();
        }
        // Reload movement listener thresholds from updated config
        if (plugin.getMovementListener() != null) {
            plugin.getMovementListener().loadConfigThresholds();
        }
        // Clear credit system group priority cache after config reload
        if (plugin.getCreditManager() != null) {
            plugin.getCreditManager().clearCache();
        }
        plugin.getLogger().info("Configuration reloaded successfully.");
    }
}
