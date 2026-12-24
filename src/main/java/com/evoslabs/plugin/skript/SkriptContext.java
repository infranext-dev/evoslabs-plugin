package com.evoslabs.plugin.skript;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;

/** Everything the plugin needs to know about the installed Skript. */
public final class SkriptContext {

    private final Plugin skript;

    private SkriptContext(Plugin skript) {
        this.skript = skript;
    }

    public static SkriptContext detect() {
        return new SkriptContext(Bukkit.getPluginManager().getPlugin("Skript"));
    }

    public boolean available() {
        return skript != null && skript.isEnabled();
    }

    public String version() {
        return skript == null ? null : skript.getDescription().getVersion();
    }

    public Plugin plugin() {
        return skript;
    }

    /**
     * The folder Skript loads scripts from. Only called when Skript is
     * present, so the cast can never run on a server without it.
     */
    public Path scriptsRoot() {
        if (!available()) return null;
        try {
            ch.njol.skript.Skript instance = ch.njol.skript.Skript.getInstance();
            if (instance == null) return null;
            Path path = instance.getScriptsFolder().toPath().toAbsolutePath().normalize();
            return path;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** Root of the folder EvosLabs owns, creating it when necessary. */
    public Path managedRoot(String folder) throws java.io.IOException {
        Path scripts = scriptsRoot();
        if (scripts == null) return null;
        Path managed = scripts.resolve(folder).normalize();
        if (!managed.startsWith(scripts)) {
            throw new java.io.IOException("sync.folder escapes the Skript scripts folder");
        }
        Files.createDirectories(managed);
        return managed;
    }
}
