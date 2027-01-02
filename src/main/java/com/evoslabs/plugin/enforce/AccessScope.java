package com.evoslabs.plugin.enforce;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Plugin-enforced filesystem access scope.
 *
 * <p>Every path is treated as server-root-relative with forward slashes. The
 * resolver rejects absolute paths, backslashes, NUL bytes, traversal
 * segments, any symlink component, and any real path outside the canonical
 * server root. The allow/deny rules are then applied to the canonical
 * relative path.</p>
 */
public final class AccessScope {
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*");

    private final Path root;
    private final Path realRoot;

    public AccessScope(Path serverRoot) throws IOException {
        this.root = serverRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("server root is not a directory: " + root);
        }
        this.realRoot = root.toRealPath();
    }

    public Path serverRoot() {
        return root;
    }

    public Path realRoot() {
        return realRoot;
    }

    /** Canonical server-root-relative path (forward slashes), without scope checks. */
    public String canonicalize(String raw) throws ScopeViolationException {
        if (raw == null || raw.isBlank()) {
            throw new ScopeViolationException("INVALID_PATH", "empty path");
        }
        if (raw.indexOf('\0') >= 0) {
            throw new ScopeViolationException("INVALID_PATH", "path contains NUL");
        }
        if (raw.contains("\\")) {
            throw new ScopeViolationException("TRAVERSAL", "backslash is not allowed: " + raw);
        }
        if (raw.startsWith("/") || DRIVE.matcher(raw).matches()) {
            throw new ScopeViolationException("TRAVERSAL", "absolute path is not allowed: " + raw);
        }
        String[] segments = raw.split("/", -1);
        Path current = root;
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new ScopeViolationException("TRAVERSAL", "unsafe path segment: " + raw);
            }
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new ScopeViolationException("SYMLINK", "symlink component rejected: " + raw);
            }
        }
        Path normalized = current.normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            throw new ScopeViolationException("TRAVERSAL", "path escapes the server root: " + raw);
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Path real = normalized.toRealPath();
                if (!real.startsWith(realRoot)) {
                    throw new ScopeViolationException("TRAVERSAL", "real path escapes the server root: " + raw);
                }
            } catch (IOException exception) {
                throw new ScopeViolationException("INVALID_PATH", "cannot resolve real path: " + raw);
            }
        } else {
            Path ancestor = normalized.getParent();
            while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                ancestor = ancestor.getParent();
            }
            if (ancestor != null) {
                try {
                    Path real = ancestor.toRealPath();
                    if (!real.startsWith(realRoot)) {
                        throw new ScopeViolationException("TRAVERSAL", "parent escapes the server root: " + raw);
                    }
                } catch (IOException exception) {
                    throw new ScopeViolationException("INVALID_PATH", "cannot resolve parent path: " + raw);
                }
            }
        }
        return root.relativize(normalized).toString().replace('\\', '/');
    }

    /** Resolve a write/delete path under the locked write scope. */
    public Path resolveWrite(String raw) throws ScopeViolationException {
        String rel = canonicalize(raw);
        String lower = lower(rel);
        checkNever(lower, rel);
        if (!isWriteAllowed(lower)) {
            throw new ScopeViolationException("SCOPE_DENIED", "write outside allowed scope: " + rel);
        }
        if (lower.endsWith(".jar")) {
            throw new ScopeViolationException("JAR_WRITE_REQUIRES_DEPLOY",
                    "generic file writes cannot target jar files: " + rel);
        }
        return root.resolve(rel);
    }

    /** Resolve a read path under the locked read scope. */
    public Path resolveRead(String raw) throws ScopeViolationException {
        String rel = canonicalize(raw);
        String lower = lower(rel);
        checkNever(lower, rel);
        if (!isReadAllowed(lower)) {
            throw new ScopeViolationException("SCOPE_DENIED", "read outside allowed scope: " + rel);
        }
        return root.resolve(rel);
    }

    /** Resolve a jar install/deploy path. Only marketplace/deploy ops may use this. */
    public Path resolveJar(OperationType type, String raw) throws ScopeViolationException {
        if (!type.isJarWrite() && type != OperationType.JAR_DELETE) {
            throw new ScopeViolationException("JAR_WRITE_REQUIRES_DEPLOY",
                    "jar access requires a marketplace or deploy operation");
        }
        String rel = canonicalize(raw);
        String lower = lower(rel);
        checkNever(lower, rel);
        if (!isWriteAllowed(lower) || !lower.startsWith("plugins/") || lower.startsWith("plugins/evoslabs/")) {
            throw new ScopeViolationException("SCOPE_DENIED", "jar path outside allowed plugins scope: " + rel);
        }
        if (!lower.endsWith(".jar")) {
            throw new ScopeViolationException("SCOPE_DENIED", "jar operation must target a .jar file: " + rel);
        }
        return root.resolve(rel);
    }

    /** Resolve based on the operation type. */
    public Path resolve(OperationType type, String raw) throws ScopeViolationException {
        return switch (type) {
            case FILE_READ -> resolveRead(raw);
            case FILE_WRITE, FILE_DELETE -> resolveWrite(raw);
            case JAR_WRITE_MARKETPLACE, JAR_WRITE_DEPLOY, JAR_DELETE -> resolveJar(type, raw);
            case COMMAND, PRIVILEGE, RESTART, SECRET_SET ->
                    throw new ScopeViolationException("INVALID_PATH", "operation has no filesystem path");
        };
    }

    public boolean isWriteAllowed(String path) {
        String lower = lower(path);
        if (lower.equals("plugins") || lower.startsWith("plugins/evoslabs/") || lower.equals("plugins/evoslabs")) {
            return false;
        }
        if (lower.startsWith("plugins/") && lower.length() > "plugins/".length()) {
            return true;
        }
        if (lower.equals("server.properties")
                || lower.equals("config/paper-global.yml")
                || lower.equals("config/paper-world-defaults.yml")
                || lower.equals("bukkit.yml")
                || lower.equals("spigot.yml")
                || lower.equals("commands.yml")
                || lower.equals("permissions.yml")
                || lower.equals("help.yml")) {
            return true;
        }
        if (lower.startsWith("world/datapacks/") && lower.length() > "world/datapacks/".length()) {
            return true;
        }
        return isPerWorldPaperWorld(lower);
    }

    public boolean isReadAllowed(String path) {
        String lower = lower(path);
        if (lower.startsWith("logs/") && lower.length() > "logs/".length()) {
            return true;
        }
        if (lower.startsWith("crash-reports/") && lower.length() > "crash-reports/".length()) {
            return true;
        }
        return lower.equals("whitelist.json")
                || lower.equals("ops.json")
                || lower.equals("banned-players.json")
                || lower.equals("banned-ips.json")
                || lower.equals("usercache.json")
                || lower.equals("eula.txt");
    }

    /** Paths that are never writable and never readable through the plugin. */
    public void checkNever(String path) throws ScopeViolationException {
        checkNever(lower(path), path);
    }

    private void checkNever(String lower, String original) throws ScopeViolationException {
        for (String blocked : new String[]{"libraries", "versions", "cache", ".paper-remapped"}) {
            if (lower.equals(blocked) || lower.startsWith(blocked + "/")) {
                throw new ScopeViolationException("NEVER_ACCESS", "never-access path: " + original);
            }
        }
        if (lower.equals("world") || lower.startsWith("world/")) {
            if (!isWorldException(lower)) {
                throw new ScopeViolationException("NEVER_ACCESS", "world data is never accessible: " + original);
            }
        }
    }

    private boolean isWorldException(String lower) {
        if (lower.startsWith("world/datapacks/") && lower.length() > "world/datapacks/".length()) {
            return true;
        }
        return isPerWorldPaperWorld(lower);
    }

    private boolean isPerWorldPaperWorld(String lower) {
        if (!lower.endsWith("/paper-world.yml")) return false;
        String prefix = lower.substring(0, lower.length() - "/paper-world.yml".length());
        return !prefix.isEmpty() && !prefix.contains("/");
    }

    /** Sensitive files are tier-raised by the policy surface. */
    public boolean isSensitive(String path) {
        return tier(lower(path)) >= 2;
    }

    /**
     * Higher values mean more sensitive. permissions.yml, commands.yml and
     * datapack functions are tier 3; other locked config files and per-world
     * paper-world.yml are tier 2; plain plugin files are tier 1.
     */
    public int tier(String path) {
        String lower = lower(path);
        if (lower.equals("permissions.yml") || lower.equals("commands.yml")
                || (lower.startsWith("world/datapacks/") && lower.endsWith(".mcfunction"))) {
            return 3;
        }
        if (lower.equals("server.properties")
                || lower.equals("config/paper-global.yml")
                || lower.equals("config/paper-world-defaults.yml")
                || lower.equals("bukkit.yml")
                || lower.equals("spigot.yml")
                || lower.equals("help.yml")
                || isPerWorldPaperWorld(lower)
                || lower.startsWith("world/datapacks/")) {
            return 2;
        }
        if (lower.startsWith("plugins/")) {
            return 1;
        }
        return 0;
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
