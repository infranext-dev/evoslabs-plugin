package com.evoslabs.plugin.skript;

import ch.njol.skript.ScriptLoader;
import ch.njol.util.OpenCloseable;
import com.evoslabs.plugin.skript.SkriptBridgeFactory.BridgeConstructor;
import com.evoslabs.plugin.skript.SkriptBridgeFactory.ClassProbe;
import com.evoslabs.plugin.skript.SkriptBridgeFactory.ProbeReport;
import com.evoslabs.plugin.testutil.FakeScheduler;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.skriptlang.skript.lang.script.Script;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkriptBridgeFactoryTest {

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
    private static final Set<String> API_CLASSES = Set.of(
            LOADER, SCRIPT_INFO, OPEN_CLOSEABLE, SCRIPT, CONFIG, NODE,
            LOG_ENTRY, RETAINING_HANDLER, LOGGER, SKRIPT
    );

    @TempDir
    Path temp;

    @Test
    void absentSkriptReturnsEmptyWithoutProbingOrConstructing() throws Exception {
        List<String> logs = new ArrayList<>();
        SkriptContext context = context(false, null, logs);
        ClassProbe probe = (name, initialize) -> {
            throw new AssertionError("absent Skript must not be probed: " + name);
        };
        BridgeConstructor constructor = (ignored, root, scheduler) -> {
            throw new AssertionError("absent Skript must not be constructed");
        };

        Optional<SkriptBridge> result = SkriptBridgeFactory.create(
                context, temp, new FakeScheduler(), probe, constructor);

        assertTrue(result.isEmpty());
        assertTrue(logs.isEmpty());
    }

    @Test
    void presentSkriptRequiresAManagedRoot() throws Exception {
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        assertThrows(NullPointerException.class, () -> SkriptBridgeFactory.create(
                context, null, new FakeScheduler(), realProbe(),
                (ignored, root, scheduler) -> stubBridge(true)));
    }

    @Test
    void missingScriptLoaderIsUnsupportedAndNeverConstructsAFallback() throws Exception {
        AtomicBoolean constructed = new AtomicBoolean();
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(),
                        probeWith(Map.of(), Set.of(LOADER)),
                        (ignored, root, scheduler) -> {
                            constructed.set(true);
                            return stubBridge(true);
                        }));

        assertTrue(error.getMessage().contains("ScriptLoader"), error.getMessage());
        assertFalse(constructed.get());
    }

    @Test
    void partialApiAggregatesAllIndependentFailures() throws Exception {
        Map<String, Class<?>> overrides = new HashMap<>();
        overrides.put(LOADER, PartialLoader.class);
        overrides.put(LOG_ENTRY, NoNodeLogEntry.class);
        overrides.put(SCRIPT, NoConfigScript.class);
        AtomicBoolean constructed = new AtomicBoolean();
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(), probeWith(overrides, Set.of()),
                        (ignored, root, scheduler) -> {
                            constructed.set(true);
                            return stubBridge(true);
                        }));

        assertAll(
                () -> assertTrue(error.getMessage().contains("getLoadedScripts"), error.getMessage()),
                () -> assertTrue(error.getMessage().contains("isAsync"), error.getMessage()),
                () -> assertTrue(error.getMessage().contains("node"), error.getMessage()),
                () -> assertTrue(error.getMessage().contains("getConfig"), error.getMessage()),
                () -> assertTrue(error.failures().size() >= 4, error.failures().toString())
        );
        assertFalse(constructed.get());
    }

    @Test
    void wrongLoadScriptsFutureGenericIsUnsupported() throws Exception {
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(),
                        probeWith(Map.of(LOADER, WrongGenericLoader.class), Set.of()),
                        (ignored, root, scheduler) -> stubBridge(true)));

        assertTrue(error.getMessage().contains("loadScripts"), error.getMessage());
        assertTrue(error.getMessage().contains("CompletableFuture"), error.getMessage());
    }

    @Test
    void missingOpenCloseableEmptyIsUnsupported() throws Exception {
        Map<String, Class<?>> overrides = new HashMap<>();
        overrides.put(LOADER, NoEmptyLoader.class);
        overrides.put(OPEN_CLOSEABLE, NoEmptyOpenCloseable.class);
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(), probeWith(overrides, Set.of()),
                        (ignored, root, scheduler) -> stubBridge(true)));

        assertTrue(error.getMessage().contains("EMPTY"), error.getMessage());
    }

    @Test
    void missingLogEntryNodeIsUnsupported() throws Exception {
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(),
                        probeWith(Map.of(LOG_ENTRY, NoNodeLogEntry.class), Set.of()),
                        (ignored, root, scheduler) -> stubBridge(true)));

        assertTrue(error.getMessage().contains("node"), error.getMessage());
    }

    @Test
    void missingScriptGetConfigIsUnsupported() throws Exception {
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(),
                        probeWith(Map.of(SCRIPT, NoConfigScript.class), Set.of()),
                        (ignored, root, scheduler) -> stubBridge(true)));

        assertTrue(error.getMessage().contains("getConfig"), error.getMessage());
    }

    @Test
    void completeApiSelectsTheModernBridge() throws Exception {
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        Optional<SkriptBridge> result = SkriptBridgeFactory.create(
                context, temp, new FakeScheduler());

        assertTrue(result.isPresent());
        assertTrue(result.orElseThrow().modernApi());
        assertEquals("ModernSkriptBridge", result.orElseThrow().getClass().getSimpleName());
    }

    @Test
    void successfulSelectionLogsTheActualSkriptVersion() throws Exception {
        List<String> logs = new ArrayList<>();
        SkriptContext context = context(true, "2.17.2-test", logs);

        Optional<SkriptBridge> result = SkriptBridgeFactory.create(
                context, temp, new FakeScheduler(), realProbe(),
                (ignored, root, scheduler) -> stubBridge(true));

        assertTrue(result.isPresent());
        assertEquals(List.of("EvosLabs Skript bridge=modern version=2.17.2-test"), logs);
    }

    @Test
    void probeCoversTheCompleteInventoryWithoutInitializingClasses() throws Exception {
        RecordingProbe probe = new RecordingProbe();
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        Optional<SkriptBridge> result = SkriptBridgeFactory.create(
                context, temp, new FakeScheduler(), probe,
                (ignored, root, scheduler) -> stubBridge(true));

        assertTrue(result.isPresent());
        assertEquals(API_CLASSES, new HashSet<>(probe.names));
        assertEquals(API_CLASSES.size(), probe.names.size(), probe.names::toString);
        assertTrue(probe.initializationFlags.stream().noneMatch(Boolean::booleanValue),
                probe.initializationFlags::toString);
    }

    @Test
    void constructionLinkageErrorIsUnsupportedAndNeverFallsBack() throws Exception {
        NoClassDefFoundError linkage = new NoClassDefFoundError("missing/ModernDependency");
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(), realProbe(),
                        (ignored, root, scheduler) -> {
                            throw linkage;
                        }));

        assertSame(linkage, error.getCause());
        assertTrue(error.getMessage().contains("ModernSkriptBridge"), error.getMessage());
    }

    @Test
    void missingPrerequisitesDoNotHideIndependentMemberFailures() throws Exception {
        Map<String, Class<?>> overrides = new HashMap<>();
        overrides.put(SCRIPT, NoConfigScript.class);
        overrides.put(LOG_ENTRY, NoNodeLogEntry.class);
        overrides.put(LOGGER, NoLogger.class);
        SkriptContext context = context(true, "2.9.0", new ArrayList<>());

        UnsupportedSkriptException error = assertThrows(UnsupportedSkriptException.class,
                () -> SkriptBridgeFactory.create(
                        context, temp, new FakeScheduler(),
                        probeWith(overrides, Set.of(CONFIG, NODE, RETAINING_HANDLER)),
                        (ignored, root, scheduler) -> stubBridge(true)));

        assertAll(
                () -> assertTrue(error.getMessage().contains("Script.getConfig"), error.getMessage()),
                () -> assertTrue(error.getMessage().contains("LogEntry.node"), error.getMessage()),
                () -> assertTrue(error.getMessage().contains("startRetainingLog"), error.getMessage())
        );
    }

    @Test
    void probeReportIsSupportedOnlyWhenThereAreNoFailures() {
        assertTrue(new ProbeReport(List.of()).supported());
        assertFalse(new ProbeReport(List.of("first", "second")).supported());
        assertEquals(List.of("first", "second"), new ProbeReport(List.of("first", "second")).failures());
    }

    private static ClassProbe realProbe() {
        return (name, initialize) -> Class.forName(
                name, false, SkriptBridgeFactoryTest.class.getClassLoader());
    }

    private static ClassProbe probeWith(Map<String, Class<?>> overrides, Set<String> missing) {
        return (name, initialize) -> {
            if (missing.contains(name)) throw new ClassNotFoundException(name);
            Class<?> replacement = overrides.get(name);
            return replacement != null ? replacement : Class.forName(
                    name, false, SkriptBridgeFactoryTest.class.getClassLoader());
        };
    }

    private static SkriptContext context(boolean available, String version, List<String> logs)
            throws ReflectiveOperationException {
        Plugin plugin = null;
        if (available) {
            PluginDescriptionFile description = new PluginDescriptionFile(
                    "Skript", version, "ch.njol.skript.Skript");
            Logger logger = new RecordingLogger(logs);
            plugin = (Plugin) Proxy.newProxyInstance(
                    SkriptBridgeFactoryTest.class.getClassLoader(),
                    new Class<?>[]{Plugin.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "isEnabled" -> true;
                        case "getDescription" -> description;
                        case "getLogger" -> logger;
                        case "getName" -> "Skript";
                        case "toString" -> "Fake Skript";
                        default -> defaultValue(method.getReturnType());
                    });
        }
        Constructor<SkriptContext> constructor = SkriptContext.class.getDeclaredConstructor(Plugin.class);
        constructor.setAccessible(true);
        return constructor.newInstance(plugin);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        return null;
    }

    private static SkriptBridge stubBridge(boolean modern) {
        return new SkriptBridge() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public String version() {
                return "test";
            }

            @Override
            public Path managedRoot() {
                return null;
            }

            @Override
            public Set<String> loadedManagedPaths(List<String> managedPaths) {
                return Set.of();
            }

            @Override
            public ReloadHandle reload(ReloadRequest request) {
                return null;
            }

            @Override
            public boolean modernApi() {
                return modern;
            }
        };
    }

    private static final class RecordingProbe implements ClassProbe {
        private final List<String> names = new ArrayList<>();
        private final List<Boolean> initializationFlags = new ArrayList<>();

        @Override
        public Class<?> load(String binaryName, boolean initialize) throws ClassNotFoundException {
            names.add(binaryName);
            initializationFlags.add(initialize);
            return Class.forName(binaryName, false, SkriptBridgeFactoryTest.class.getClassLoader());
        }
    }

    private static final class RecordingLogger extends Logger {
        private final List<String> messages;

        private RecordingLogger(List<String> messages) {
            super("SkriptBridgeFactoryTest", null);
            this.messages = messages;
        }

        @Override
        public void log(Level level, String message) {
            messages.add(message);
        }
    }

    /** Loader fixture with getLoadedScripts and isAsync absent. */
    public static class PartialLoader {
        public static CompletableFuture<ScriptLoader.ScriptInfo> loadScripts(
                Set files, OpenCloseable closeable) {
            return null;
        }

        public static ScriptLoader.ScriptInfo unloadScripts(Set scripts) {
            return null;
        }
    }

    /** The erased method exists, but its future carries the wrong type. */
    public static class WrongGenericLoader {
        public static CompletableFuture<String> loadScripts(Set files, OpenCloseable closeable) {
            return null;
        }

        public static ScriptLoader.ScriptInfo unloadScripts(Set scripts) {
            return null;
        }

        public static Set<Script> getLoadedScripts() {
            return Set.of();
        }

        public static boolean isAsync() {
            return false;
        }
    }

    public interface NoEmptyOpenCloseable {
        void open();
        void close();
    }

    /** Matches the replacement OpenCloseable, but has no EMPTY field. */
    public static class NoEmptyLoader {
        public static CompletableFuture<ScriptLoader.ScriptInfo> loadScripts(
                Set files, NoEmptyOpenCloseable closeable) {
            return null;
        }

        public static ScriptLoader.ScriptInfo unloadScripts(Set scripts) {
            return null;
        }

        public static Set<Script> getLoadedScripts() {
            return Set.of();
        }

        public static boolean isAsync() {
            return false;
        }
    }

    public static class NoNodeLogEntry {
        public Level getLevel() {
            return Level.INFO;
        }

        public String getMessage() {
            return "message";
        }
    }

    public static class NoLogger {
    }

    public static class NoConfigScript {
    }
}
