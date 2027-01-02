package com.evoslabs.plugin.redact;

import java.util.List;

/** Encrypted on-server secret vault with a plugin-only restore map. */
public interface Vault {

    void store(String path, String placeholder, String plaintext);

    /** Plaintext for a placeholder owned by {@code path}; null when unknown or cross-file. */
    String restore(String path, String placeholder);

    /** Path that owns the placeholder, or null when unknown. */
    String ownerOf(String placeholder);

    /** Replaces the expected placeholder multiset for {@code path}. */
    void recordExpected(String path, List<String> placeholders);

    /** Expected placeholder multiset from the last redacted output for {@code path}. */
    List<String> expected(String path);
}
