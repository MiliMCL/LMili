package fun.bm.mili.lmili.config;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.commands.CommandRegister;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;

public class ConfigManager {
    // volatile: written on the config-load thread, read from registration
    // callers on other threads; without it a stale false could re-queue
    // work that will never run (or drop work that should run).
    private static volatile boolean initialized = false;
    /** Guards the registration/final-load handoff so no task is lost. */
    private static final Object INIT_LOCK = new Object();
    private static boolean finalLoadDrained = false; // guarded by INIT_LOCK
    private static boolean transformedAccepted = false; // guarded by INIT_LOCK
    // Mili start - fix: use ConcurrentHashMap instead of HashMap for thread safety
    private static final ConcurrentMap<String, ConfigsInstance> configfiles = new ConcurrentHashMap<>();
    private static final Collection<Runnable> runnableBeforeFinalLoad = new ConcurrentLinkedQueue<>();
    private static final Map<TransformedConfig, String[]> needTransformedConfigs = new ConcurrentHashMap<>();
    // String[]:
    // 0 -> origin key
    // 1 -> target key
    // 2 -> origin full path
    // 3 -> target full path

    // 修复：配置加载超时时间，防止无限阻塞启动
    private static final long CONFIG_LOAD_TIMEOUT_SECONDS = 30;

    public static void initConfigs() {
        configfiles.put("lmili", ConfigsInstance.of(
                new java.io.File("lmili_config"),
                "lmili",
                "lmili_config.toml",
                "lmiliconfig",
                "fun.bm.mili.config.modules"
        ));
        preLoad();
    }

    public static void preLoad() {
        CompletableFuture<?>[] futures = configfiles.values().stream()
                .map(config -> CompletableFuture.runAsync(() -> {
                    try {
                        config.preLoadConfig();
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to preload config", e);
                    }
                }))
                .toArray(CompletableFuture[]::new);
        // 修复：使用带超时的 join，防止无限阻塞启动
        try {
            CompletableFuture.allOf(futures).get(CONFIG_LOAD_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new RuntimeException("Config preLoad timed out after " + CONFIG_LOAD_TIMEOUT_SECONDS + "s", e);
        } catch (Exception e) {
            throw new RuntimeException("Config preLoad failed", e);
        }
        acceptTransformedConfigs();
    }

    public static void loadConfigFiles() {
        runTaskBeforeFinalLoad();
        CompletableFuture<?>[] futures = configfiles.values().stream()
                .map(config -> CompletableFuture.runAsync(config::finalizeLoadConfig))
                .toArray(CompletableFuture[]::new);
        // 修复：使用带超时的 join，防止无限阻塞启动
        try {
            CompletableFuture.allOf(futures).get(CONFIG_LOAD_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new RuntimeException("Config load timed out after " + CONFIG_LOAD_TIMEOUT_SECONDS + "s", e);
        } catch (Exception e) {
            throw new RuntimeException("Config load failed", e);
        }
        CommandRegister.register(); // register command after config loaded to enable some command didn't depend on config files
        initialized = true;
        // Mili start - coordinator: register all built-in components once config is ready.
        // Components are only registered here; they are started by RegionTickBootstrap
        // once the shared scheduler exists (dependency-ordered startup).
        try {
            fun.bm.mili.lmili.coordinator.MiliCoordinatorBootstrap.install();
        } catch (Throwable t) {
            com.mojang.logging.LogUtils.getLogger().warn(
                    "[ConfigManager] Coordinator install failed (degraded)", t);
        }
        // Mili end
    }

    public static void registerRunnableBeforeFinalLoad(Runnable runnable) {
        synchronized (INIT_LOCK) {
            if (!finalLoadDrained) {
                runnableBeforeFinalLoad.add(runnable);
                return;
            }
        }
        // Final load already drained the queue: run immediately instead of
        // silently dropping the task (the old check-then-add could also lose
        // a task registered concurrently with the drain).
        runnable.run();
    }

    public static void registerTransformedConfig(@NotNull String origin, @NotNull String target, @NotNull String originKey, @NotNull String targetKey, TransformedConfig transformedConfig) {
        synchronized (INIT_LOCK) {
            if (!transformedAccepted && !initialized) {
                needTransformedConfigs.put(transformedConfig, new String[]{origin, target, originKey, targetKey});
                return;
            }
        }
        // Too late to apply (acceptTransformedConfigs already ran): warn
        // instead of silently dropping the registration.
        com.mojang.logging.LogUtils.getLogger().warn(
                "[ConfigManager] Transformed config {} registered after config load; ignored",
                transformedConfig.name());
    }

    public static ConfigsInstance getConfigs(String name) {
        return configfiles.get(name);
    }

    private static void runTaskBeforeFinalLoad() {
        // Poll-drain instead of forEach+clear: tasks registered while the
        // drain runs are either picked up by this loop or (once drained is
        // marked under the same lock) run immediately by the registrant.
        // Nothing is cleared without running. A throwing task propagates
        // and leaves the rest queued for a later call, as before.
        while (true) {
            final Runnable task;
            synchronized (INIT_LOCK) {
                task = ((ConcurrentLinkedQueue<Runnable>) runnableBeforeFinalLoad).poll();
                if (task == null) {
                    finalLoadDrained = true;
                    return;
                }
            }
            task.run();
        }
    }

    private static void acceptTransformedConfigs() {
        // Snapshot + mark accepted under the lock so a concurrent
        // registration is either in the snapshot or warned-and-ignored,
        // never added after iteration and then cleared unprocessed.
        final List<Map.Entry<TransformedConfig, String[]>> pending;
        synchronized (INIT_LOCK) {
            transformedAccepted = true;
            pending = new ArrayList<>(needTransformedConfigs.entrySet());
            needTransformedConfigs.clear();
        }
        Set<ConfigsInstance> toReload = new HashSet<>();
        for (Map.Entry<TransformedConfig, String[]> entry : pending) {
            String[] config = entry.getValue();
            TransformedConfig transformedConfig = entry.getKey();
            ConfigsInstance origin = getConfigs(config[0]);
            ConfigsInstance target = getConfigs(config[1]);
            if (origin == null || target == null) continue;
            TomlConfigData originConfig = origin.getFileInstance();
            TomlConfigData targetConfig = target.getFileInstance();

            final String oldConfigKeyName = config[2];
            final String newConfigKeyName = config[3];
            Object oldValue = originConfig.get(oldConfigKeyName);
            if (oldValue != null) {
                boolean success = true;
                if (transformedConfig.transform()) {
                    try {
                        for (Class<? extends DefaultTransformLogic> logic : transformedConfig.transformLogic()) {
                            oldValue = logic.getDeclaredConstructor().newInstance().transform(oldValue);
                        }
                        oldValue = new DefaultTransformLogic().transform(oldValue);
                        targetConfig.set(newConfigKeyName, oldValue);
                        if (transformedConfig.transformComments()) {
                            targetConfig.setComment(newConfigKeyName, originConfig.getComment(oldConfigKeyName));
                        }
                    } catch (Exception e) {
                        success = false;
                        target.logger.error("Failed to transform removed config {}!", transformedConfig.name());
                    }
                }

                if (success) origin.removeConfig(oldConfigKeyName, transformedConfig.directory());
            }
            toReload.add(target);
            toReload.add(origin);
        }
        toReload.forEach(ConfigsInstance::saveConfigs);
    }
}