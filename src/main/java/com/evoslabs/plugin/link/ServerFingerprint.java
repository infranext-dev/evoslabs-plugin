package com.evoslabs.plugin.link;

import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.util.MinecraftVersions;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** What the server tells the backend about itself on link and on every poll. */
public final class ServerFingerprint {

    private ServerFingerprint() {
    }

    public static ApiTypes.ServerInfo capture(String configuredName, String pluginVersion) {
        Plugin skript = Bukkit.getPluginManager().getPlugin("Skript");
        ApiTypes.ServerInfo info = new ApiTypes.ServerInfo();
        info.name = configuredName == null || configuredName.isBlank()
                ? Bukkit.getServer().getName()
                : configuredName.trim();
        info.fork = Bukkit.getName();
        info.mcVersion = MinecraftVersions.fromBukkit(Bukkit.getBukkitVersion());
        info.skriptVersion = skript == null ? null : skript.getDescription().getVersion();
        info.pluginVersion = pluginVersion;
        info.addons = installedPluginNames();

        List<ServerState.EnabledPlugin> enabled =
                ServerState.enabledPlugins(pluginSnapshots());
        info.installedPlugins = ServerState.installedPlugins(enabled);
        info.permissionPluginPresent = ServerState.permissionPluginPresent(
                enabled, vaultPermissionProviderRegistered());
        // defaultPlayerCapabilities stays null (omitted): Bukkit does not
        // expose reliable permission defaults for vanilla commands.
        return info;
    }

    /**
     * True when Vault is enabled and a Vault permission provider service is
     * registered. Vault itself is only an API, so without a registered
     * provider this stays false. Any reflection or service failure fails
     * closed (false) and never claims a grant path.
     */
    static boolean vaultPermissionProviderRegistered() {
        try {
            Plugin vault = Bukkit.getPluginManager().getPlugin("Vault");
            if (vault == null || !vault.isEnabled()) return false;
            ClassLoader loader = vault.getClass().getClassLoader();
            if (loader == null) return false;
            Class<?> permissionClass = loader.loadClass("net.milkbowl.vault.permission.Permission");
            Collection<?> registrations =
                    Bukkit.getServicesManager().getRegistrations(permissionClass);
            return registrations != null && !registrations.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Every installed plugin name. The backend matches the project's declared
     * addons against this list; sending all names avoids a brittle
     * display-name-to-plugin-name mapping in the plugin.
     */
    private static List<String> installedPluginNames() {
        return Arrays.stream(Bukkit.getPluginManager().getPlugins())
                .map(plugin -> plugin.getDescription().getName())
                .filter(name -> name != null && !name.isBlank())
                .sorted(Comparator.comparing(String::toLowerCase))
                .limit(64)
                .toList();
    }

    private static List<ServerState.PluginSnapshot> pluginSnapshots() {
        return Arrays.stream(Bukkit.getPluginManager().getPlugins())
                .map(plugin -> new ServerState.PluginSnapshot(
                        plugin.getDescription().getName(),
                        plugin.getDescription().getVersion(),
                        plugin.isEnabled()))
                .filter(snapshot -> snapshot.name() != null && !snapshot.name().isBlank())
                .toList();
    }

    /**
     * True when every field the backend stores is unchanged, so a heartbeat
     * can omit the whole info object and keep the stored state intact.
     */
    public static boolean sameInfo(ApiTypes.ServerInfo first, ApiTypes.ServerInfo second) {
        if (first == second) return true;
        if (first == null || second == null) return false;
        return Objects.equals(first.name, second.name)
                && Objects.equals(first.fork, second.fork)
                && Objects.equals(first.mcVersion, second.mcVersion)
                && Objects.equals(first.skriptVersion, second.skriptVersion)
                && Objects.equals(first.pluginVersion, second.pluginVersion)
                && Objects.equals(first.addons, second.addons)
                && Objects.equals(first.installedPlugins, second.installedPlugins)
                && Objects.equals(first.permissionPluginPresent, second.permissionPluginPresent)
                && Objects.equals(first.defaultPlayerCapabilities, second.defaultPlayerCapabilities);
    }

    public static String skriptVersion() {
        Plugin skript = Bukkit.getPluginManager().getPlugin("Skript");
        return skript == null ? null : skript.getDescription().getVersion();
    }
}
