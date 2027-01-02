package com.evoslabs.plugin.enforce;

/** Receives a validated secret.set value for encrypted on-server storage. */
@FunctionalInterface
public interface SecretSink {
    /** Stores the value and returns its non-secret placeholder token. */
    String store(String key, String value);
}
