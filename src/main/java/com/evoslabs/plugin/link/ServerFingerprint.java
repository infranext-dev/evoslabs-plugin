package com.evoslabs.plugin.link;

import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.util.MinecraftVersions;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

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
        return info;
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

    public static String skriptVersion() {
        Plugin skript = Bukkit.getPluginManager().getPlugin("Skript");
        return skript == null ? null : skript.getDescription().getVersion();
    }
}
