package com.evoslabs.plugin;

import com.evoslabs.plugin.command.EvosLabsCommand;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

public final class EvosLabsPlugin extends JavaPlugin {

    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();

    @Override
    public void onEnable() {
        saveDefaultConfig();

        PluginCommand command = getCommand("evoslabs");
        if (command != null) {
            EvosLabsCommand executor = new EvosLabsCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        getComponentLogger().info(MINI_MESSAGE.deserialize("<green>EvosLabs plugin enabled successfully.</green>"));
    }

    @Override
    public void onDisable() {
        getComponentLogger().info(MINI_MESSAGE.deserialize("<yellow>EvosLabs plugin disabled.</yellow>"));
    }

    public static MiniMessage miniMessage() {
        return MINI_MESSAGE;
    }
}
