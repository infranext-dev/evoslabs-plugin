package com.evoslabs.plugin.skript;

import com.evoslabs.plugin.util.PluginScheduler;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/** Selects the modern bridge only when every Skript API it uses is present. */
public final class SkriptBridgeFactory {
    private static final String LOADER = "ch.njol.skript.ScriptLoader";
    private static final String SCRIPT_INFO = "ch.njol.skript.ScriptLoader$ScriptInfo";
    private static final String OPEN_CLOSEABLE = "ch.njol.util.OpenCloseable";
    private static final String SCRIPT = "org.skriptlang.skript.lang.script.Script";
    private static final String CONFIG = "ch.njol.skript.config.Config";
    private static final String NODE = "ch.njol.skript.config.Node";
    private static final String LOG_ENTRY = "ch.njol.skript.log.LogEntry";
    private static final String RETAINING_HANDLER = "ch.njol.skript.log.RetainingLogHandler";
    private static final String LOGGER = "ch.njol.skript.log.SkriptLogger";
    private static final String SKRIPT = "ch.njol.skript.Skript";

    private SkriptBridgeFactory() {
    }

    @FunctionalInterface
    interface ClassProbe {
        Class<?> load(String binaryName, boolean initialize) throws ClassNotFoundException;
    }

    record ProbeReport(List<String> failures) {
        ProbeReport {
            failures = List.copyOf(failures);
        }

        boolean supported() {
            return failures.isEmpty();
        }
    }

    /** Keeps construction behind the same linkage boundary as the reflective probe. */
    @FunctionalInterface
    interface BridgeConstructor {
        SkriptBridge construct(SkriptContext context, Path managedRoot, PluginScheduler scheduler);
    }

    /**
     * @param managedRoot the folder EvosLabs owns; every project path is
     *                    relative to it, so the bridge can find its files.
     */
    public static Optional<SkriptBridge> create(
            SkriptContext context, Path managedRoot, PluginScheduler scheduler)
            throws UnsupportedSkriptException {
        return create(context, managedRoot, scheduler,
                SkriptBridgeFactory::loadDefault, SkriptBridgeFactory::constructModern);
    }

    static Optional<SkriptBridge> create(
            SkriptContext context, Path managedRoot, PluginScheduler scheduler, ClassProbe classProbe)
            throws UnsupportedSkriptException {
        return create(context, managedRoot, scheduler, classProbe, SkriptBridgeFactory::constructModern);
    }

    static Optional<SkriptBridge> create(
            SkriptContext context,
            Path managedRoot,
            PluginScheduler scheduler,
            ClassProbe classProbe,
            BridgeConstructor constructor) throws UnsupportedSkriptException {
        Objects.requireNonNull(context, "context");
        if (!context.available()) return Optional.empty();
        Objects.requireNonNull(managedRoot, "managedRoot");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(classProbe, "classProbe");
        Objects.requireNonNull(constructor, "constructor");

        ProbeReport report = probe(classProbe);
        if (!report.supported()) {
            throw new UnsupportedSkriptException(report.failures());
        }

        SkriptBridge bridge;
        try {
            bridge = constructor.construct(context, managedRoot, scheduler);
        } catch (LinkageError error) {
            throw new UnsupportedSkriptException(
                    List.of("ModernSkriptBridge construction/linkage failed: " + describe(error)), error);
        }
        Objects.requireNonNull(bridge, "bridge");
        context.plugin().getLogger().info(
                "EvosLabs Skript bridge=modern version=" + context.version());
        return Optional.of(bridge);
    }

    private static Class<?> loadDefault(String binaryName, boolean initialize)
            throws ClassNotFoundException {
        return Class.forName(binaryName, initialize, SkriptBridgeFactory.class.getClassLoader());
    }

    private static SkriptBridge constructModern(
            SkriptContext context, Path managedRoot, PluginScheduler scheduler) {
        return new ModernSkriptBridge(context, managedRoot, scheduler);
    }

    /** Probe every class and member used by the modern bridge and its context. */
    static ProbeReport probe(ClassProbe classProbe) {
        List<String> failures = new ArrayList<>();

        // Load every class independently and never initialize it during probing.
        Class<?> loader = loadClass(classProbe, LOADER, failures);
        Class<?> scriptInfo = loadClass(classProbe, SCRIPT_INFO, failures);
        Class<?> openCloseable = loadClass(classProbe, OPEN_CLOSEABLE, failures);
        Class<?> script = loadClass(classProbe, SCRIPT, failures);
        Class<?> config = loadClass(classProbe, CONFIG, failures);
        Class<?> node = loadClass(classProbe, NODE, failures);
        Class<?> logEntry = loadClass(classProbe, LOG_ENTRY, failures);
        Class<?> retainingHandler = loadClass(classProbe, RETAINING_HANDLER, failures);
        Class<?> logger = loadClass(classProbe, LOGGER, failures);
        Class<?> skript = loadClass(classProbe, SKRIPT, failures);

        if (loader != null && openCloseable != null) {
            Method loadScripts = method(LOADER, loader, "loadScripts", CompletableFuture.class,
                    true, failures, Set.class, openCloseable);
            if (loadScripts != null && scriptInfo != null) {
                checkLoadScriptsFuture(loadScripts, scriptInfo, failures);
            }
        }
        if (loader != null) {
            // The return comparison is skipped only if ScriptInfo itself is absent;
            // method existence and its erased Set parameter remain independently visible.
            method(LOADER, loader, "unloadScripts", scriptInfo,
                    true, failures, Set.class);
            method(LOADER, loader, "getLoadedScripts", Set.class, true, failures);
            method(LOADER, loader, "isAsync", boolean.class, true, failures);
        }

        if (openCloseable != null) {
            field(OPEN_CLOSEABLE, openCloseable, "EMPTY", openCloseable, true, failures);
        }
        if (script != null) {
            method(SCRIPT, script, "getConfig", config, false, failures);
        }
        if (config != null) {
            method(CONFIG, config, "getFile", File.class, false, failures);
        }

        if (logEntry != null) {
            method(LOG_ENTRY, logEntry, "getLevel", Level.class, false, failures);
            method(LOG_ENTRY, logEntry, "getMessage", String.class, false, failures);
            field(LOG_ENTRY, logEntry, "node", node, false, failures);
        }
        if (node != null) {
            method(NODE, node, "getLine", int.class, false, failures);
            method(NODE, node, "getConfig", config, false, failures);
        }

        if (retainingHandler != null) {
            method(RETAINING_HANDLER, retainingHandler, "getLog", Collection.class, false, failures);
            method(RETAINING_HANDLER, retainingHandler, "stop", void.class, false, failures);
        }
        if (logger != null) {
            method(LOGGER, logger, "startRetainingLog", retainingHandler, true, failures);
            method(LOGGER, logger, "logAll", void.class, true, failures, Collection.class);
        }
        if (skript != null) {
            method(SKRIPT, skript, "getInstance", skript, true, failures);
            method(SKRIPT, skript, "getScriptsFolder", File.class, false, failures);
        }

        return new ProbeReport(failures);
    }

    private static Class<?> loadClass(ClassProbe classProbe, String binaryName, List<String> failures) {
        try {
            Class<?> loaded = classProbe.load(binaryName, false);
            if (loaded == null) {
                failures.add(binaryName + " class probe returned null");
            }
            return loaded;
        } catch (ClassNotFoundException exception) {
            failures.add(binaryName + " class is missing");
        } catch (LinkageError | RuntimeException exception) {
            failures.add(binaryName + " class probe failed: " + describe(exception));
        }
        return null;
    }

    private static Method method(
            String ownerName,
            Class<?> owner,
            String name,
            Class<?> expectedReturn,
            boolean expectedStatic,
            List<String> failures,
            Class<?>... parameterTypes) {
        String signature = signature(ownerName, name, parameterTypes);
        try {
            Method method = owner.getMethod(name, parameterTypes);
            if (expectedReturn != null && method.getReturnType() != expectedReturn) {
                failures.add(signature + " has return " + method.getReturnType().getTypeName()
                        + ", expected " + expectedReturn.getTypeName());
            }
            if (Modifier.isStatic(method.getModifiers()) != expectedStatic) {
                failures.add(signature + (expectedStatic ? " must be static" : " must be an instance method"));
            }
            return method;
        } catch (NoSuchMethodException exception) {
            failures.add(signature + " is missing");
        } catch (LinkageError | RuntimeException exception) {
            failures.add(signature + " probe failed: " + describe(exception));
        }
        return null;
    }

    private static void field(
            String ownerName,
            Class<?> owner,
            String name,
            Class<?> expectedType,
            boolean expectedStatic,
            List<String> failures) {
        String signature = ownerName + "." + name;
        try {
            Field field = owner.getField(name);
            // Deliberately inspect only the Field shape; never read a static value.
            if (expectedType != null && field.getType() != expectedType) {
                failures.add(signature + " has type " + field.getType().getTypeName()
                        + ", expected " + expectedType.getTypeName());
            }
            if (Modifier.isStatic(field.getModifiers()) != expectedStatic) {
                failures.add(signature + (expectedStatic ? " must be static" : " must be an instance field"));
            }
        } catch (NoSuchFieldException exception) {
            failures.add(signature + " is missing");
        } catch (LinkageError | RuntimeException exception) {
            failures.add(signature + " probe failed: " + describe(exception));
        }
    }

    private static void checkLoadScriptsFuture(
            Method method, Class<?> scriptInfo, List<String> failures) {
        try {
            Type genericReturn = method.getGenericReturnType();
            boolean valid = genericReturn instanceof ParameterizedType parameterized
                    && parameterized.getRawType() == CompletableFuture.class
                    && parameterized.getActualTypeArguments().length == 1
                    && parameterized.getActualTypeArguments()[0] == scriptInfo;
            if (!valid) {
                failures.add(LOADER + ".loadScripts(Set, OpenCloseable) generic return must be "
                        + "CompletableFuture<" + SCRIPT_INFO + ">");
            }
        } catch (LinkageError | RuntimeException exception) {
            failures.add(LOADER + ".loadScripts generic return probe failed: " + describe(exception));
        }
    }

    private static String signature(String ownerName, String name, Class<?>... parameterTypes) {
        List<String> parameters = new ArrayList<>();
        for (Class<?> parameterType : parameterTypes) parameters.add(parameterType.getSimpleName());
        return ownerName + "." + name + "(" + String.join(", ", parameters) + ")";
    }

    private static String describe(Throwable throwable) {
        return throwable.getClass().getSimpleName()
                + (throwable.getMessage() == null ? "" : ": " + throwable.getMessage());
    }
}
