package com.evoslabs.plugin.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The plain Minecraft version behind Bukkit's version string.
 *
 * `Bukkit.getBukkitVersion()` carries the fork's build suffix —
 * "1.21.11-R0.1-SNAPSHOT" on legacy Paper, "26.3-build.278" on current
 * Paper — while the backend expects the plain version ("1.21.11", "26.3").
 * The leading numeric run is that version; a nonblank string that does not
 * start with one is passed through unchanged so a custom fork's version is
 * never silently rewritten.
 */
public final class MinecraftVersions {

    private static final Pattern LEADING_NUMERIC_VERSION = Pattern.compile("^\\d+(?:\\.\\d+)*");

    private MinecraftVersions() {
    }

    public static String fromBukkit(String bukkitVersion) {
        if (bukkitVersion == null || bukkitVersion.isBlank()) {
            return bukkitVersion;
        }
        Matcher matcher = LEADING_NUMERIC_VERSION.matcher(bukkitVersion);
        return matcher.find() ? matcher.group() : bukkitVersion;
    }
}
