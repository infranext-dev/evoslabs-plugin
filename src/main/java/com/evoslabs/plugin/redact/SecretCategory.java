package com.evoslabs.plugin.redact;

/** Redaction layers applied in-plugin before egress. */
public enum SecretCategory {
    KEY_NAME,
    KNOWN_FORMAT,
    ENTROPY,
    JDBC_WEBHOOK_RCON,
    IP
}
