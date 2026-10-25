package com.evoslabs.plugin.api;

/** A non-2xx API response, preserving the machine-readable code. */
public final class ApiException extends Exception {

    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** The token is no longer valid: the link must be made again. */
    public boolean isUnauthorized() {
        return status == 401 || status == 403;
    }

    /** The project behind the link no longer exists. */
    public boolean isRelinkRequired() {
        return status == 410;
    }

    public boolean isConflict() {
        return status == 409;
    }
}
