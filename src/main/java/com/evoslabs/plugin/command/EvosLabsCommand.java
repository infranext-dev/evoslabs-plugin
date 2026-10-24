package com.evoslabs.plugin.command;

import com.evoslabs.plugin.EvosLabsPlugin;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

public final class EvosLabsCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("status", "link", "sync", "reload");
    private final EvosLabsPlugin plugin;
    private final MiniMessage mm;

    public EvosLabsCommand(EvosLabsPlugin plugin) {
        this.plugin = plugin;
        this.mm = EvosLabsPlugin.miniMessage();
    }

    @Override
    public boolean onCommand(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String label,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission("evoslabs.admin")) {
            sender.sendMessage(mm.deserialize("<red>You do not have permission to use this command.</red>"));
            return true;
        }

        if (args.length == 0) {
            sendUsage(sender);
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "status" -> handleStatus(sender);
            case "link" -> handleLink(sender, args);
            case "sync" -> handleSync(sender);
            case "reload" -> handleReload(sender);
            default -> sendUsage(sender);
        }

        return true;
    }

    private void handleStatus(CommandSender sender) {
        String token = plugin.getConfig().getString("api.token", "");
        boolean linked = token != null && !token.isBlank();
        if (linked) {
            sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <green>Server is linked to EvosLabs.</green>"));
        } else {
            sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <yellow>Server is not linked yet. Use /evoslabs link <token></yellow>"));
        }
    }

    private void handleLink(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(mm.deserialize("<red>Usage: /evoslabs link <pairing-token></red>"));
            return;
        }
        String token = args[1].trim();
        plugin.getConfig().set("api.token", token);
        plugin.saveConfig();
        sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <green>Pairing token saved. Server linked.</green>"));
    }

    private void handleSync(CommandSender sender) {
        sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <gray>Syncing scripts with EvosLabs workspace...</gray>"));
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadConfig();
        sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <green>Configuration reloaded.</green>"));
    }

    private void sendUsage(CommandSender sender) {
        sender.sendMessage(mm.deserialize("<gold>[EvosLabs]</gold> <gray>Commands:</gray> <white>/evoslabs <status|link|sync|reload></white>"));
    }

    @Override
    public @Nullable List<String> onTabComplete(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String alias,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission("evoslabs.admin")) {
            return List.of();
        }

        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            List<String> matches = new ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(prefix)) {
                    matches.add(sub);
                }
            }
            return matches;
        }

        return List.of();
    }
}
