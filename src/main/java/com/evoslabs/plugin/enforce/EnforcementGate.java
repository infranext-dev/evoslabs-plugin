package com.evoslabs.plugin.enforce;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Single enforcement entry point for plugin operations.
 *
 * <p>It combines canonical path scope checks, jar-write gating, typed
 * secret.set validation and per-server-hour circuit breaker budgets. Every
 * rejection returns a structured decision and never echoes secret values.</p>
 */
public final class EnforcementGate {
    private static final Pattern SECRET_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,127}");
    private static final int MAX_SECRET_VALUE_BYTES = 64 * 1024;

    private final AccessScope scope;
    private final CircuitBreaker breaker;
    private final SecretSink secretSink;

    public EnforcementGate(AccessScope scope, CircuitBreaker breaker, SecretSink secretSink) {
        this.scope = scope;
        this.breaker = breaker;
        this.secretSink = secretSink;
    }

    public AccessScope scope() {
        return scope;
    }

    public CircuitBreaker breaker() {
        return breaker;
    }

    public Decision authorize(Operation operation) {
        if (operation == null) {
            return Decision.deny("INVALID_OPERATION", "operation is required");
        }
        OperationType type = operation.type();
        try {
            if (type != OperationType.SECRET_SET && type != OperationType.COMMAND
                    && type != OperationType.PRIVILEGE && type != OperationType.RESTART) {
                scope.resolve(type, operation.path());
            }
        } catch (ScopeViolationException exception) {
            return Decision.deny(exception.code(), exception.getMessage());
        }
        if (type == OperationType.SECRET_SET) {
            return authorizeSecretSet((Operation.SecretSet) operation);
        }
        if (type == OperationType.COMMAND) {
            String command = ((Operation.Command) operation).command();
            if (command == null || command.isBlank()) {
                return Decision.deny("INVALID_COMMAND", "command is required");
            }
        }
        if (type == OperationType.PRIVILEGE) {
            String action = ((Operation.Privilege) operation).action();
            if (action == null || action.isBlank()) {
                return Decision.deny("INVALID_PRIVILEGE", "privilege action is required");
            }
        }
        CircuitBreaker.Category category = CircuitBreaker.categoryFor(type);
        return breaker.tryAcquire(category);
    }

    private Decision authorizeSecretSet(Operation.SecretSet secret) {
        String key = secret.key();
        String value = secret.value();
        if (key == null || !SECRET_KEY.matcher(key).matches()) {
            return Decision.deny("INVALID_SECRET_KEY", "secret key must match [A-Za-z][A-Za-z0-9_.-]{0,127}");
        }
        if (value == null || value.isEmpty()) {
            return Decision.deny("INVALID_SECRET_VALUE", "secret value is required");
        }
        if (value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_SECRET_VALUE_BYTES) {
            return Decision.deny("INVALID_SECRET_VALUE", "secret value exceeds 64 KiB");
        }
        if (secretSink == null) {
            return Decision.deny("SECRET_STORE_UNAVAILABLE", "no secret store is configured");
        }
        String placeholder;
        try {
            placeholder = secretSink.store(key, value);
        } catch (RuntimeException exception) {
            return Decision.deny("SECRET_STORE_FAILED", "secret could not be stored");
        }
        if (placeholder == null || placeholder.isBlank()) {
            return Decision.deny("SECRET_STORE_FAILED", "secret store returned no placeholder");
        }
        return Decision.allow(placeholder);
    }

    /** Loads breaker state from disk and wires save-on-mutation. */
    public static EnforcementGate open(
            java.nio.file.Path serverRoot,
            java.nio.file.Path dataFolder,
            LongSupplier clock,
            SecretSink secretSink
    ) throws IOException {
        AccessScope scope = new AccessScope(serverRoot);
        CircuitBreakerStore store = new CircuitBreakerStore(dataFolder);
        CircuitBreaker breaker = store.load(() -> clock.getAsLong());
        breaker.onMutation(() -> store.save(breaker));
        return new EnforcementGate(scope, breaker, secretSink);
    }

    @FunctionalInterface
    public interface LongSupplier {
        long getAsLong();
    }
}
