package me.koyere.antiafkplus.integrations;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

/**
 * Registers and queries AntiAFKPlus custom WorldGuard region flags.
 *
 * <p><b>Why a separate class:</b> WorldGuard only accepts custom flags while its flag registry is
 * still open, which is during the {@code onLoad()} phase of other plugins. Any attempt to register
 * from {@code onEnable()} throws {@code IllegalStateException}. {@link WorldGuardIntegration} is
 * built much later (integration phase of {@code onEnable}), so registration cannot live there.</p>
 *
 * <p>Up to v3.2.1 {@code config.yml} advertised {@code integrations.worldguard.region-flags}
 * ({@code afk-allowed}, {@code afk-timeout}, {@code afk-rewards}) but no code ever registered
 * them, and the plugin had no {@code onLoad()} at all. The flags therefore never appeared in
 * {@code /rg flags} and could not be set on any region. This class implements the missing half.</p>
 *
 * <p>Everything is done through reflection so the plugin keeps working with no WorldGuard on the
 * classpath, matching the existing design of {@link WorldGuardIntegration}. All failures are
 * non-fatal: a server without WorldGuard, or with an incompatible WorldGuard version, simply ends
 * up with no registered flags and falls back to config-only zone behavior.</p>
 */
public final class WorldGuardFlags {

    /** Region flag name: whether players are allowed to stay AFK inside the region. */
    public static final String FLAG_AFK_ALLOWED = "afk-allowed";

    /** Region flag name: per-region AFK timeout override, in seconds. */
    public static final String FLAG_AFK_TIMEOUT = "afk-timeout";

    /** Region flag name: whether AFK rewards may be earned inside the region. */
    public static final String FLAG_AFK_REWARDS = "afk-rewards";

    /**
     * Successfully registered (or pre-existing) flag objects, keyed by flag name.
     *
     * <p>Written exactly once, at the end of {@link #register(Plugin)}, as a fully built immutable
     * map. The field is {@code volatile} so publication is safe for any reader thread. Current
     * callers all query from the main thread, but this class makes no such assumption.</p>
     */
    private static volatile Map<String, Object> registeredFlags = Collections.emptyMap();

    private static boolean registrationAttempted = false;

    private WorldGuardFlags() {
        // Static utility holder.
    }

    /**
     * Registers the custom flags with WorldGuard's flag registry.
     *
     * <p>MUST be called from the plugin's {@code onLoad()}. Calling it later is harmless but will
     * fail to register anything because WorldGuard locks its registry on enable.</p>
     *
     * <p>Idempotent: repeated calls do nothing after the first attempt.</p>
     *
     * @param plugin the plugin instance, used only for logging
     */
    public static synchronized void register(Plugin plugin) {
        if (registrationAttempted) {
            return;
        }
        registrationAttempted = true;

        Logger logger = plugin.getLogger();

        // getPlugin() is enough here: during onLoad the WorldGuard plugin object already exists
        // (softdepend guarantees WorldGuard is loaded before us) even though it is not enabled yet.
        if (Bukkit.getPluginManager().getPlugin("WorldGuard") == null) {
            return;
        }

        Object registry = getFlagRegistry(logger);
        if (registry == null) {
            return;
        }

        // Built locally, then published in one volatile write so readers never observe a
        // partially populated map.
        Map<String, Object> flags = new LinkedHashMap<>();

        // afk-allowed / afk-rewards default to ALLOW so that a region which never sets them does
        // not accidentally restrict anything for plugins reading through WorldGuard's own query
        // API. AntiAFKPlus itself reads raw region values (see queryFlag) and treats "unset" as
        // "fall back to config", so these defaults never override config.yml.
        registerStateFlag(registry, FLAG_AFK_ALLOWED, true, flags, logger);
        registerIntegerFlag(registry, FLAG_AFK_TIMEOUT, flags, logger);
        registerStateFlag(registry, FLAG_AFK_REWARDS, true, flags, logger);

        registeredFlags = Collections.unmodifiableMap(flags);

        if (flags.isEmpty()) {
            logger.warning("WorldGuard detected but no AntiAFKPlus region flags could be registered. "
                    + "Zone management will fall back to config-only behavior.");
        } else {
            logger.info("WorldGuard region flags registered: " + String.join(", ", flags.keySet())
                    + " (usable with /region flag <region> <flag> <value>)");
        }
    }

    /**
     * @return true when at least one custom flag is available for querying
     */
    public static boolean isAvailable() {
        return !registeredFlags.isEmpty();
    }

    /**
     * @return an unmodifiable view of the registered flag names
     */
    public static java.util.Set<String> getRegisteredFlagNames() {
        return Collections.unmodifiableSet(registeredFlags.keySet());
    }

    /**
     * Reads the effective value of a custom flag at a location.
     *
     * <p>Region values are read directly via {@code ProtectedRegion#getFlag}, walking applicable
     * regions from highest to lowest priority and returning the first explicitly set value. This
     * deliberately avoids WorldGuard's {@code queryValue} API, which would substitute the flag's
     * default value and make "operator never set this flag" indistinguishable from "operator set
     * it to the default" — a distinction AntiAFKPlus needs in order to fall back to config.yml.</p>
     *
     * @param location  location to test; may be {@code null}
     * @param flagName  one of the {@code FLAG_*} constants
     * @return the raw flag value, or {@code null} when unset, unavailable, or on any error
     */
    public static Object queryFlag(Location location, String flagName) {
        Object flag = registeredFlags.get(flagName);
        if (flag == null || location == null || location.getWorld() == null) {
            return null;
        }

        try {
            Object regionSet = getApplicableRegions(location);
            if (regionSet == null) {
                return null;
            }

            Method getRegions = handles().getRegions;
            Iterable<?> regions = (Iterable<?>) getRegions.invoke(regionSet);

            Object bestValue = null;
            int bestPriority = Integer.MIN_VALUE;

            for (Object region : regions) {
                Object value = handles().regionGetFlag.invoke(region, flag);
                if (value == null) {
                    continue;
                }
                int priority = (int) handles().regionGetPriority.invoke(region);
                if (priority > bestPriority) {
                    bestPriority = priority;
                    bestValue = value;
                }
            }
            return bestValue;
        } catch (Throwable t) {
            // Reflection failures are expected on unsupported WorldGuard versions; degrade to
            // "flag not set" rather than spamming the console on a per-tick code path.
            return null;
        }
    }

    /**
     * Convenience reader for {@code StateFlag} values.
     *
     * @return {@code TRUE} for ALLOW, {@code FALSE} for DENY, {@code null} when the flag is unset
     */
    public static Boolean queryStateFlag(Location location, String flagName) {
        Object value = queryFlag(location, flagName);
        if (value == null) {
            return null;
        }
        // StateFlag values are the com.sk89q.worldguard.protection.flags.StateFlag.State enum.
        return "ALLOW".equalsIgnoreCase(value.toString());
    }

    /**
     * Convenience reader for {@code IntegerFlag} values.
     *
     * @return the integer value, or {@code null} when unset or not numeric
     */
    public static Integer queryIntegerFlag(Location location, String flagName) {
        Object value = queryFlag(location, flagName);
        if (value instanceof Number number) {
            return number.intValue();
        }
        return null;
    }

    // ===================== Internal reflection helpers =====================

    /**
     * Obtains {@code WorldGuard.getInstance().getFlagRegistry()}.
     *
     * @return the registry, or {@code null} when unavailable
     */
    private static Object getFlagRegistry(Logger logger) {
        try {
            Class<?> wgClass = Class.forName("com.sk89q.worldguard.WorldGuard");
            Object wg = wgClass.getMethod("getInstance").invoke(null);
            return wgClass.getMethod("getFlagRegistry").invoke(wg);
        } catch (Throwable t) {
            logger.warning("Could not access WorldGuard's flag registry (" + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + "). AntiAFKPlus region flags will be unavailable.");
            return null;
        }
    }

    /**
     * Registers a {@code StateFlag} (ALLOW / DENY).
     */
    private static void registerStateFlag(Object registry, String name, boolean defaultAllow,
                                         Map<String, Object> target, Logger logger) {
        try {
            Class<?> stateFlagClass = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag");
            Object flag = stateFlagClass.getConstructor(String.class, boolean.class)
                    .newInstance(name, defaultAllow);
            storeFlag(registry, name, flag, target);
        } catch (Throwable t) {
            handleRegistrationFailure(registry, name, t, target, logger);
        }
    }

    /**
     * Registers an {@code IntegerFlag}.
     */
    private static void registerIntegerFlag(Object registry, String name,
                                            Map<String, Object> target, Logger logger) {
        try {
            Class<?> integerFlagClass = Class.forName("com.sk89q.worldguard.protection.flags.IntegerFlag");
            Object flag = integerFlagClass.getConstructor(String.class).newInstance(name);
            storeFlag(registry, name, flag, target);
        } catch (Throwable t) {
            handleRegistrationFailure(registry, name, t, target, logger);
        }
    }

    /**
     * Pushes a freshly built flag into WorldGuard's registry and records it locally.
     */
    private static void storeFlag(Object registry, String name, Object flag,
                                  Map<String, Object> target) throws Exception {
        Class<?> flagClass = Class.forName("com.sk89q.worldguard.protection.flags.Flag");
        registry.getClass().getMethod("register", flagClass).invoke(registry, flag);
        target.put(name, flag);
    }

    /**
     * Recovers from a failed registration.
     *
     * <p>The common recoverable case is a flag conflict: another plugin (or a previous load of this
     * plugin during a reload) already registered a flag under the same name. In that case the
     * existing flag is reused so queries keep working instead of silently returning nothing.</p>
     */
    private static void handleRegistrationFailure(Object registry, String name, Throwable failure,
                                                  Map<String, Object> target, Logger logger) {
        Object existing = lookupExistingFlag(registry, name);
        if (existing != null) {
            target.put(name, existing);
            logger.info("WorldGuard flag '" + name + "' was already registered; reusing the existing flag.");
            return;
        }
        Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
        logger.warning("Failed to register WorldGuard flag '" + name + "': "
                + cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }

    /**
     * Looks a flag up by name in the registry, used to recover from conflicts.
     */
    private static Object lookupExistingFlag(Object registry, String name) {
        try {
            return registry.getClass().getMethod("get", String.class).invoke(registry, name);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Resolves applicable regions at a Bukkit location, adapting through WorldEdit.
     */
    private static Object getApplicableRegions(Location location) throws Exception {
        Handles h = handles();
        Object weLoc = h.bukkitAdapt.invoke(null, location);
        Object query = h.createQuery.invoke(h.regionContainer);
        return h.getApplicableRegions.invoke(query, weLoc);
    }

    // ---------------------------------------------------------------------
    // Reflection handle cache
    //
    // queryFlag runs on the AFK check path (once per tracked player per cycle), so resolving
    // Class.forName / getMethod on every call would be wasteful. All handles are resolved once,
    // lazily, after WorldGuard has enabled.
    // ---------------------------------------------------------------------

    private static volatile Handles cachedHandles;

    /**
     * Immutable bundle of resolved reflection handles.
     */
    private static final class Handles {
        final Method bukkitAdapt;
        final Object regionContainer;
        final Method createQuery;
        final Method getApplicableRegions;
        final Method getRegions;
        final Method regionGetFlag;
        final Method regionGetPriority;

        Handles(Method bukkitAdapt, Object regionContainer, Method createQuery, Method getApplicableRegions,
                Method getRegions, Method regionGetFlag, Method regionGetPriority) {
            this.bukkitAdapt = bukkitAdapt;
            this.regionContainer = regionContainer;
            this.createQuery = createQuery;
            this.getApplicableRegions = getApplicableRegions;
            this.getRegions = getRegions;
            this.regionGetFlag = regionGetFlag;
            this.regionGetPriority = regionGetPriority;
        }
    }

    /**
     * Resolves (once) and returns the reflection handles needed for flag queries.
     *
     * @throws Exception when WorldGuard/WorldEdit classes or methods are unavailable
     */
    private static Handles handles() throws Exception {
        Handles local = cachedHandles;
        if (local != null) {
            return local;
        }

        synchronized (WorldGuardFlags.class) {
            if (cachedHandles != null) {
                return cachedHandles;
            }

            Class<?> bukkitAdapterClass = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter");
            Method bukkitAdapt = bukkitAdapterClass.getMethod("adapt", Location.class);

            Class<?> wgClass = Class.forName("com.sk89q.worldguard.WorldGuard");
            Object wg = wgClass.getMethod("getInstance").invoke(null);
            Object platform = wgClass.getMethod("getPlatform").invoke(wg);
            Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
            Method createQuery = container.getClass().getMethod("createQuery");

            Class<?> weLocationClass = Class.forName("com.sk89q.worldedit.util.Location");
            Object sampleQuery = createQuery.invoke(container);
            Method getApplicableRegions = sampleQuery.getClass()
                    .getMethod("getApplicableRegions", weLocationClass);

            Class<?> regionSetClass = Class.forName("com.sk89q.worldguard.protection.ApplicableRegionSet");
            Method getRegions = regionSetClass.getMethod("getRegions");

            Class<?> regionClass = Class.forName(
                    "com.sk89q.worldguard.protection.regions.ProtectedRegion");
            Method regionGetFlag = findGetFlagMethod(regionClass);
            if (regionGetFlag == null) {
                throw new NoSuchMethodException("ProtectedRegion#getFlag(Flag)");
            }
            Method regionGetPriority = regionClass.getMethod("getPriority");

            cachedHandles = new Handles(bukkitAdapt, container, createQuery, getApplicableRegions,
                    getRegions, regionGetFlag, regionGetPriority);
            return cachedHandles;
        }
    }

    /**
     * Finds {@code ProtectedRegion#getFlag(Flag)}.
     *
     * <p>The method is generic, so it is located by name and arity rather than by exact parameter
     * type to stay resilient across WorldGuard versions.</p>
     */
    private static Method findGetFlagMethod(Class<?> regionClass) {
        List<Method> candidates = java.util.Arrays.stream(regionClass.getMethods())
                .filter(m -> m.getName().equals("getFlag") && m.getParameterCount() == 1)
                .toList();
        return candidates.isEmpty() ? null : candidates.get(0);
    }
}
