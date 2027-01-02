package com.evoslabs.plugin.enforce;

import com.evoslabs.plugin.util.AtomicFiles;
import com.evoslabs.plugin.util.Json;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Persists circuit breaker timestamps in plugins/EvosLabs/enforcement-breaker.json. */
public final class CircuitBreakerStore {
    private final Path file;

    public CircuitBreakerStore(Path dataFolder) {
        this.file = dataFolder.resolve("enforcement-breaker.json");
    }

    public Path file() {
        return file;
    }

    public CircuitBreaker load(LongSupplierLike clock) {
        CircuitBreaker breaker = new CircuitBreaker(clock::now);
        if (!Files.isRegularFile(file)) return breaker;
        try {
            Type type = new TypeToken<Map<String, List<Long>>>() { }.getType();
            Map<String, List<Long>> raw = Json.gson().fromJson(Files.readString(file), type);
            if (raw == null) return breaker;
            Map<CircuitBreaker.Category, List<Long>> restored = new LinkedHashMap<>();
            for (Map.Entry<String, List<Long>> entry : raw.entrySet()) {
                try {
                    restored.put(CircuitBreaker.Category.valueOf(entry.getKey()),
                            entry.getValue() == null ? List.of() : entry.getValue());
                } catch (IllegalArgumentException ignored) {
                    // Unknown category from a newer or corrupt file: ignore it.
                }
            }
            breaker.restore(restored);
        } catch (RuntimeException | IOException ignored) {
            // A corrupt state must not disable the breaker; start with empty budgets.
        }
        return breaker;
    }

    public void save(CircuitBreaker breaker) {
        Map<String, List<Long>> raw = new LinkedHashMap<>();
        for (Map.Entry<CircuitBreaker.Category, List<Long>> entry : breaker.snapshot().entrySet()) {
            raw.put(entry.getKey().name(), new ArrayList<>(entry.getValue()));
        }
        try {
            AtomicFiles.writeString(file, Json.gson().toJson(raw));
        } catch (IOException ignored) {
            // Best effort: an in-memory breaker still enforces limits for this run.
        }
    }

    @FunctionalInterface
    public interface LongSupplierLike {
        long now();
    }
}
