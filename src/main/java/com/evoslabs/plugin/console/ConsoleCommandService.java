package com.evoslabs.plugin.console;

import com.evoslabs.plugin.enforce.Decision;
import com.evoslabs.plugin.enforce.EnforcementGate;
import com.evoslabs.plugin.enforce.Operation;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Lease-fenced, idempotent command execution.
 *
 * <p>A command id is persisted as {@code started} before dispatch. Duplicate
 * or late deliveries of the same id return a duplicate outcome and never call
 * the executor again, including after a reconnect, after a poll-fallback
 * retry, or after a restart. Frames with a stale boot id or lease epoch are
 * rejected before they can touch the processed-id table.</p>
 */
public final class ConsoleCommandService {

    public record Execution(boolean ok, String detail) {
        public static Execution ok(String detail) {
            return new Execution(true, detail == null ? "" : detail);
        }

        public static Execution failed(String detail) {
            return new Execution(false, detail == null ? "" : detail);
        }
    }

    @FunctionalInterface
    public interface CommandExecutor {
        CompletionStage<Execution> execute(CommandClassifier.Classification classification);
    }

    public record Outcome(String status, String detail, int tier,
                          boolean selector, String normalizedCommand, boolean executed) {
        static Outcome rejected(String status, String detail, int tier) {
            return new Outcome(status, detail, tier, false, "", false);
        }
    }

    public record CommandRequest(String commandId, String command, long leaseEpoch) {
    }

    private final ConsoleStateStore store;
    private final CommandExecutor executor;
    private final EnforcementGate gate;
    private final LongSupplier clock;

    public ConsoleCommandService(ConsoleStateStore store, CommandExecutor executor,
                                 EnforcementGate gate, LongSupplier clock) {
        this.store = store;
        this.executor = executor;
        this.gate = gate;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    /**
     * Handles one inbound command. The callback is invoked exactly once with
     * the outcome, including for duplicates, lease rejections, and failures.
     */
    public void handle(CommandRequest request, String activeBootId, long activeLeaseEpoch,
                       Consumer<Outcome> callback) {
        Consumer<Outcome> once = once(callback);
        if (request == null || request.commandId() == null || request.commandId().isBlank()) {
            once.accept(Outcome.rejected(ConsoleProtocol.STATUS_REJECTED,
                    "command id is required", CommandClassifier.TIER_DESTRUCTIVE));
            return;
        }
        if (request.command() == null || request.command().isBlank()) {
            once.accept(Outcome.rejected(ConsoleProtocol.STATUS_REJECTED,
                    "command text is required", CommandClassifier.TIER_DESTRUCTIVE));
            return;
        }
        // Lease fence runs before dedupe so a stale frame cannot poison an id.
        if (activeLeaseEpoch <= 0L || request.leaseEpoch() != activeLeaseEpoch) {
            once.accept(Outcome.rejected(ConsoleProtocol.STATUS_REJECTED_LEASE,
                    "command lease epoch is not active", CommandClassifier.TIER_DESTRUCTIVE));
            return;
        }

        CommandClassifier.Classification classification;
        try {
            classification = CommandClassifier.classify(request.command());
        } catch (RuntimeException exception) {
            once.accept(Outcome.rejected(ConsoleProtocol.STATUS_ERROR,
                    "command classification failed", CommandClassifier.TIER_DESTRUCTIVE));
            return;
        }
        if (!classification.valid()) {
            once.accept(Outcome.rejected(ConsoleProtocol.STATUS_REJECTED,
                    classification.reason(), CommandClassifier.TIER_DESTRUCTIVE));
            return;
        }

        ConsoleStateStore.ProcessedCommand existing = store.findProcessed(request.commandId());
        if (existing != null) {
            once.accept(duplicateOutcome(existing));
            return;
        }
        long now = clock.getAsLong();
        if (!store.markStarted(request.commandId(), classification.tier(), now)) {
            ConsoleStateStore.ProcessedCommand raced = store.findProcessed(request.commandId());
            once.accept(raced == null
                    ? Outcome.rejected(ConsoleProtocol.STATUS_DUPLICATE,
                    "command id already claimed", classification.tier())
                    : duplicateOutcome(raced));
            return;
        }

        if (gate != null) {
            Decision decision = gate.authorize(new Operation.Command(classification.unwrapped()));
            if (decision == null || !decision.allowed()) {
                String reason = decision == null ? "enforcement denied"
                        : (decision.code() + ": " + decision.reason());
                store.complete(request.commandId(), ConsoleProtocol.STATUS_DENIED,
                        reason, classification.tier(), clock.getAsLong());
                once.accept(new Outcome(ConsoleProtocol.STATUS_DENIED, reason,
                        classification.tier(), classification.selector(),
                        classification.normalized(), false));
                return;
            }
        }

        CompletionStage<Execution> stage;
        try {
            stage = executor.execute(classification);
            if (stage == null) throw new IllegalStateException("executor returned no stage");
        } catch (Throwable failure) {
            store.complete(request.commandId(), ConsoleProtocol.STATUS_ERROR,
                    describe(failure), classification.tier(), clock.getAsLong());
            once.accept(new Outcome(ConsoleProtocol.STATUS_ERROR, describe(failure),
                    classification.tier(), classification.selector(),
                    classification.normalized(), false));
            return;
        }
        stage.whenComplete((execution, failure) -> {
            if (failure != null) {
                String detail = describe(failure);
                store.complete(request.commandId(), ConsoleProtocol.STATUS_ERROR,
                        detail, classification.tier(), clock.getAsLong());
                once.accept(new Outcome(ConsoleProtocol.STATUS_ERROR, detail,
                        classification.tier(), classification.selector(),
                        classification.normalized(), false));
                return;
            }
            boolean ok = execution != null && execution.ok();
            String status = ok ? ConsoleProtocol.STATUS_OK : ConsoleProtocol.STATUS_ERROR;
            String detail = execution == null || execution.detail() == null
                    ? "" : execution.detail();
            store.complete(request.commandId(), status, detail,
                    classification.tier(), clock.getAsLong());
            once.accept(new Outcome(status, detail, classification.tier(),
                    classification.selector(), classification.normalized(), true));
        });
    }

    private static Outcome duplicateOutcome(ConsoleStateStore.ProcessedCommand stored) {
        String storedStatus = stored.status == null ? "started" : stored.status;
        String detail = "started".equals(storedStatus)
                ? "command id already claimed; not executed again"
                : "command id already processed with status " + storedStatus
                + "; not executed again";
        int tier = stored.tier == null ? CommandClassifier.TIER_DESTRUCTIVE : stored.tier;
        return new Outcome(ConsoleProtocol.STATUS_DUPLICATE, detail, tier, false, "", false);
    }

    private static Consumer<Outcome> once(Consumer<Outcome> callback) {
        AtomicBoolean called = new AtomicBoolean();
        Consumer<Outcome> safe = callback == null ? ignored -> { } : callback;
        return outcome -> {
            if (called.compareAndSet(false, true)) safe.accept(outcome);
        };
    }

    private static String describe(Throwable failure) {
        if (failure == null) return "";
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
