package com.evoslabs.plugin.skript;

import java.util.List;

/** A present Skript installation does not expose the complete modern API. */
public final class UnsupportedSkriptException extends Exception {
    private final List<String> failures;

    public UnsupportedSkriptException(List<String> failures) {
        this(failures, null);
    }

    public UnsupportedSkriptException(List<String> failures, Throwable cause) {
        super(message(failures), cause);
        this.failures = List.copyOf(failures);
    }

    public List<String> failures() {
        return failures;
    }

    private static String message(List<String> failures) {
        return "Unsupported Skript API: " + String.join("; ", failures);
    }
}
