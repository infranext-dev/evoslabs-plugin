package com.evoslabs.plugin.command;

import com.evoslabs.plugin.EvosLabsPlugin;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.link.LinkService;
import com.evoslabs.plugin.link.WarningEvaluator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** /evos — the admin surface in game. */
public final class EvosCommand implements CommandExecutor, TabCompleter {

    public static final String RELOAD_BUSY_MESSAGE =
            "Cannot reload while a sync or link operation is active.";
    private static final List<String> SUBCOMMANDS =
            List.of("link", "status", "sync", "unlink", "reload", "help");
    private static final Component PREFIX = Component.text("[EvosLabs] ", NamedTextColor.GOLD);

    private final EvosLabsPlugin plugin;

    public EvosCommand(EvosLabsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String label,
            @NotNull String @NotNull [] args
    ) {
        if (!sender.hasPermission("evoslabs.admin")) {
            send(sender, "You do not have permission to use this command.", NamedTextColor.RED);
            return true;
        }
        if (args.length == 0) {
            help(sender);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "link" -> link(sender, args);
            case "status" -> status(sender);
            case "sync" -> plugin.poller().requestSync(message -> send(sender, message, NamedTextColor.GRAY));
            case "unlink" -> plugin.links().unlink(message -> send(sender, message, NamedTextColor.YELLOW));
            case "reload" -> {
                if (plugin.reloadPlugin()) {
                    send(sender, "Configuration reloaded.", NamedTextColor.GREEN);
                } else {
                    send(sender, RELOAD_BUSY_MESSAGE, NamedTextColor.RED);
                }
            }
            default -> help(sender);
        }
        return true;
    }

    private void link(CommandSender sender, String[] args) {
        if (args.length < 2) {
            send(sender, "Usage: /evos link <pairing-code>", NamedTextColor.RED);
            return;
        }
        String code = args[1].trim();
        if (code.length() < 4) {
            send(sender, "That pairing code is not valid.", NamedTextColor.RED);
            return;
        }
        send(sender, "Checking the pairing code…", NamedTextColor.GRAY);
        plugin.links().link(
                code,
                message -> send(sender, message, NamedTextColor.RED),
                result -> {
                    send(sender, "Linked to " + result.projectName() + ".", NamedTextColor.GREEN);
                    if (result.warnings().isEmpty()) {
                        send(sender, "Minecraft and Skript versions match the project.", NamedTextColor.GRAY);
                    } else {
                        for (ApiTypes.Warning warning : result.warnings()) {
                            send(sender, warning.message, "error".equals(warning.severity)
                                    ? NamedTextColor.RED
                                    : NamedTextColor.YELLOW);
                        }
                    }
                    send(sender, "Run /evos sync, or use the Load button in the workspace.", NamedTextColor.GRAY);
                }
        );
    }

    private void status(CommandSender sender) {
        if (!plugin.poller().linked()) {
            send(sender, "This server is not linked. Open the project Overview in EvosLabs and use \"Link with server\".",
                    NamedTextColor.YELLOW);
            return;
        }
        send(sender, "Linked. Project id: " + safe(plugin.poller().projectId()), NamedTextColor.GREEN);

        long lastSeen = plugin.poller().lastSeenAt();
        if (lastSeen == 0) {
            send(sender, "Waiting for the first successful poll…", NamedTextColor.GRAY);
        } else {
            send(sender, "Last contact: " + ago(lastSeen), NamedTextColor.GRAY);
        }

        ApiTypes.ServerInfo info = plugin.poller().info();
        if (info != null) {
            send(sender, "Server: " + info.mcVersion + " " + info.fork
                    + ", Skript " + (info.skriptVersion == null ? "missing" : info.skriptVersion)
                    + ", plugin " + info.pluginVersion, NamedTextColor.GRAY);
        }

        ApiTypes.Manifest manifest = plugin.poller().manifest();
        if (manifest != null && info != null) {
            List<ApiTypes.Warning> warnings = WarningEvaluator.evaluate(manifest, info);
            if (warnings.isEmpty()) {
                send(sender, "Versions and addons match the project.", NamedTextColor.GRAY);
            } else {
                for (ApiTypes.Warning warning : warnings) {
                    send(sender, warning.message, "error".equals(warning.severity)
                            ? NamedTextColor.RED
                            : NamedTextColor.YELLOW);
                }
            }
        }

        String error = plugin.poller().lastError();
        if (error != null) send(sender, error, NamedTextColor.RED);
    }

    private void help(CommandSender sender) {
        send(sender, "Commands:", NamedTextColor.GRAY);
        send(sender, "/evos link <code> — pair this server with a project", NamedTextColor.WHITE);
        send(sender, "/evos status — show link and version status", NamedTextColor.WHITE);
        send(sender, "/evos sync — queue a sync now", NamedTextColor.WHITE);
        send(sender, "/evos unlink — revoke this server's link", NamedTextColor.WHITE);
        send(sender, "/evos reload — reload config.yml", NamedTextColor.WHITE);
    }

    private void send(CommandSender sender, String message, NamedTextColor color) {
        sender.sendMessage(PREFIX.append(Component.text(message, color)));
    }

    private String safe(String value) {
        return value == null ? "(none yet)" : value;
    }

    private String ago(long timestamp) {
        Duration duration = Duration.between(Instant.ofEpochMilli(timestamp), Instant.now());
        long seconds = Math.max(0, duration.toSeconds());
        if (seconds < 60) return seconds + "s ago";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m ago";
        return (minutes / 60) + "h ago";
    }

    @Override
    public @Nullable List<String> onTabComplete(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String alias,
            @NotNull String @NotNull [] args
    ) {
        if (!sender.hasPermission("evoslabs.admin")) return List.of();
        if (args.length != 1) return List.of();
        String prefix = args[0].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String subcommand : SUBCOMMANDS) {
            if (subcommand.startsWith(prefix)) matches.add(subcommand);
        }
        return matches;
    }
}
