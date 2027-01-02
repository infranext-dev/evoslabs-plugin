package com.evoslabs.plugin.redact;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Thread-safe in-memory vault used by tests and pure redaction paths. */
public final class InMemoryVault implements Vault {
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, List<String>> expected = new LinkedHashMap<>();

    private record Entry(String path, String plaintext) {
    }

    @Override
    public synchronized void store(String path, String placeholder, String plaintext) {
        entries.put(placeholder, new Entry(path, plaintext));
    }

    @Override
    public synchronized String restore(String path, String placeholder) {
        Entry entry = entries.get(placeholder);
        if (entry == null || !entry.path().equals(path)) return null;
        return entry.plaintext();
    }

    @Override
    public synchronized String ownerOf(String placeholder) {
        Entry entry = entries.get(placeholder);
        return entry == null ? null : entry.path();
    }

    @Override
    public synchronized void recordExpected(String path, List<String> placeholders) {
        expected.put(path, placeholders == null ? List.of() : List.copyOf(placeholders));
    }

    @Override
    public synchronized List<String> expected(String path) {
        return new ArrayList<>(expected.getOrDefault(path, List.of()));
    }
}
