package com.evoslabs.plugin.skript;

import java.nio.file.Path;
import java.util.Set;

/**
 * Chooses the reload implementation by looking for the modern API reflectively.
 *
 * Reflection matters: `ModernSkriptBridge` references classes that do not
 * exist on Skript 2.7, and loading it there fails at link time. The factory
 * therefore never mentions those classes in a signature and catches any
 * {@link LinkageError} before falling back to commands.
 */
public final class SkriptBridgeFactory {

    private SkriptBridgeFactory() {
    }

    /**
     * @param managedRoot the folder EvosLabs owns; every project path is
     *                    relative to it, so both bridges need it to find the
     *                    files they must load or reload.
     */
    public static SkriptBridge create(SkriptContext context, Path managedRoot) {
        if (!context.available() || managedRoot == null) return null;
        try {
            Class<?> loader = Class.forName("ch.njol.skript.ScriptLoader");
            Class<?> openCloseable = Class.forName("ch.njol.util.OpenCloseable");
            loader.getMethod("loadScripts", Set.class, openCloseable);
            loader.getMethod("unloadScripts", Set.class);
            loader.getMethod("getLoadedScripts");
            loader.getMethod("isAsync");
            Class<?> script = Class.forName("org.skriptlang.skript.lang.script.Script");
            script.getMethod("getConfig");
            return new ModernSkriptBridge(context, managedRoot);
        } catch (Throwable ignored) {
            return new LegacySkriptBridge(context, managedRoot);
        }
    }
}
