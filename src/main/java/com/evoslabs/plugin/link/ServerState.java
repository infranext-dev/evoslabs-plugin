package com.evoslabs.plugin.link;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure rules for the optional server-state fields the plugin reports.
 *
 * <p>Permission detection is deliberately fail-safe: it reports true only for
 * a known permission plugin that is actually enabled, or for a Vault permission
 * provider service that is actually registered. Vault alone is not a grant
 * path, so Vault without a provider reports false. Disabled plugins are
 * excluded before any classification.</p>
 */
public final class ServerState {

    private static final int MAX_INSTALLED_PLUGINS = 200;
    private static final int MAX_PLUGIN_ENTRY_LENGTH = 64;

    /** Same known permission-plugin list as the EvosLabs backend. */
    private static final Set<String> KNOWN_PERMISSION_PLUGINS = Set.of(
            "luckperms",
            "permissionsex",
            "permissionsbukkit",
            "groupmanager",
            "allperms",
            "zpermissions"
    );

    private ServerState() {
    }

    /** One plugin as reported by the server, including whether it is enabled. */
    public record PluginSnapshot(String name, String version, boolean enabled) {
    }

    /** One enabled plugin after filtering. */
    public record EnabledPlugin(String name, String version) {
    }

    /** Normalized plugin name key: lowercase alphanumeric only. */
    public static String pluginKey(String name) {
        if (name == null) return "";
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** Keeps only enabled plugins with a non-blank name. */
    public static List<EnabledPlugin> enabledPlugins(Collection<PluginSnapshot> plugins) {
        if (plugins == null || plugins.isEmpty()) return List.of();
        List<EnabledPlugin> out = new ArrayList<>();
        for (PluginSnapshot plugin : plugins) {
            if (plugin == null || !plugin.enabled()) continue;
            if (plugin.name() == null || plugin.name().isBlank()) continue;
            out.add(new EnabledPlugin(plugin.name().trim(), plugin.version()));
        }
        return List.copyOf(out);
    }

    /**
     * Enabled plugin names and versions, sorted case-insensitively, bounded to
     * the backend's wire limits (200 entries, 64 characters each).
     */
    public static List<String> installedPlugins(Collection<EnabledPlugin> enabledPlugins) {
        if (enabledPlugins == null || enabledPlugins.isEmpty()) return List.of();
        List<EnabledPlugin> sorted = new ArrayList<>();
        for (EnabledPlugin plugin : enabledPlugins) {
            if (plugin == null || plugin.name() == null || plugin.name().isBlank()) continue;
            sorted.add(plugin);
        }
        sorted.sort(Comparator.comparing(plugin -> plugin.name().toLowerCase(Locale.ROOT)));
        Set<String> out = new LinkedHashSet<>();
        for (EnabledPlugin plugin : sorted) {
            String version = plugin.version() == null ? "" : plugin.version().trim();
            String name = plugin.name().trim();
            String label = version.isEmpty() ? name : name + " " + version;
            if (label.length() > MAX_PLUGIN_ENTRY_LENGTH) {
                label = label.substring(0, MAX_PLUGIN_ENTRY_LENGTH);
            }
            out.add(label);
            if (out.size() >= MAX_INSTALLED_PLUGINS) break;
        }
        return List.copyOf(out);
    }

    /**
     * True only when an enabled known permission plugin is present, or when
     * Vault is enabled and a Vault permission provider service is actually
     * registered. Never true for Vault alone or for a disabled plugin.
     */
    public static boolean permissionPluginPresent(
            Collection<EnabledPlugin> enabledPlugins,
            boolean vaultPermissionProviderRegistered
    ) {
        if (enabledPlugins == null) return false;
        boolean vaultEnabled = false;
        for (EnabledPlugin plugin : enabledPlugins) {
            if (plugin == null || plugin.name() == null) continue;
            String key = pluginKey(plugin.name());
            if (key.isEmpty()) continue;
            if ("vault".equals(key)) {
                vaultEnabled = true;
                continue;
            }
            if (KNOWN_PERMISSION_PLUGINS.contains(key)) return true;
        }
        return vaultEnabled && vaultPermissionProviderRegistered;
    }
}
