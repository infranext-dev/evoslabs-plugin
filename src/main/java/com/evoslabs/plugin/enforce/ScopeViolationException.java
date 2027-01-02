package com.evoslabs.plugin.enforce;

import java.io.IOException;

/** A path or operation was rejected by the plugin-enforced access scope. */
public final class ScopeViolationException extends IOException {
    private final String code;

    public ScopeViolationException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
