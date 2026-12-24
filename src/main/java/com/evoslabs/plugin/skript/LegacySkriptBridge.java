package com.evoslabs.plugin.skript;

import org.bukkit.Bukkit;
import org.bukkit.command.ConsoleCommandSender;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Older Skript (before the ScriptLoader reload API): reload through the same
 * `/sk reload` command an admin would type.
 *
 * There is no per-script unload on these versions, so a deleted script forces
 * `sk reload all`; the result reports `fullReload` so the UI and the agent can
 * see that it happened. Errors come from the console capture.
 */
final class LegacySkriptBridge implements SkriptBridge {

    private final SkriptContext context;
    private final Path managedRoot;

    LegacySkriptBridge(SkriptContext context, Path managedRoot) {
        this.context = context;
        this.managedRoot = managedRoot;
    }

    @Override
    public boolean available() {
        return context.available();
    }

    @Override
    public String version() {
        return context.version();
    }

    @Override
    public Path managedRoot() {
        return managedRoot;
    }

    @Override
    public boolean modernApi() {
        return false;
    }

    /** Unknown on this Skript version; the planner trusts stored hashes. */
    @Override
    public Set<String> loadedManagedPaths(List<String> managedPaths) {
        return null;
    }

    @Override
    public ReloadHandle reload(ReloadRequest request) {
        boolean fullReload = request.fullReload() || !request.removed().isEmpty();
        ConsoleCommandSender console = Bukkit.getConsoleSender();
        boolean reloaded = false;

        if (fullReload) {
            reloaded = Bukkit.dispatchCommand(console, "sk reload all");
        } else {
            for (String path : request.changed()) {
                if (Bukkit.dispatchCommand(console, "sk reload " + skriptName(path))) {
                    reloaded = true;
                }
            }
        }

        ReloadReport report = new ReloadReport(reloaded, fullReload, List.of(), Set.of(), false);
        CompletableFuture<ReloadReport> completion = CompletableFuture.completedFuture(report);
        return new ReloadHandle() {
            @Override
            public CompletableFuture<ReloadReport> completion() {
                return completion;
            }

            @Override
            public void cancel() {
                // Legacy command execution has already finished synchronously.
            }
        };
    }

    /**
     * `/sk reload` resolves names against Skript's scripts folder, not the
     * EvosLabs folder, so `scripts/hello.sk` has to become
     * `evoslabs/scripts/hello.sk` here.
     */
    String skriptName(String projectPath) {
        return SkriptPaths.skriptName(context.scriptsRoot(), managedRoot, projectPath);
    }
}
