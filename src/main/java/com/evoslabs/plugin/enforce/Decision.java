package com.evoslabs.plugin.enforce;

/** Result of an enforcement decision. Never carries a secret value. */
public record Decision(
        boolean allowed,
        String code,
        String reason,
        long retryAfterMs,
        String placeholder
) {
    public static final String ALLOWED = "ALLOWED";

    public static Decision allow() {
        return new Decision(true, ALLOWED, "", 0L, null);
    }

    public static Decision allow(String placeholder) {
        return new Decision(true, ALLOWED, "", 0L, placeholder);
    }

    public static Decision deny(String code, String reason) {
        return new Decision(false, code, reason, 0L, null);
    }

    public static Decision deny(String code, String reason, long retryAfterMs) {
        return new Decision(false, code, reason, retryAfterMs, null);
    }
}
