package com.evoslabs.plugin.console;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.util.PluginScheduler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs the console session, log capture, and HTTP poll fallback.
 *
 * <p>When the WebSocket handshake is not active, a periodic HTTP poll carries
 * pending console commands, lease updates, acks, and rules. Both transports
 * feed the same lease-fenced, idempotent command service, so a duplicate
 * command delivered by both never executes twice.</p>
 */
public final class ConsoleService {
    private final PluginScheduler scheduler;
    private final Supplier<PluginSettings> settings;
    private final ServerTokenStore tokenStore;
    private final Supplier<EvosApiClient> api;
    private final ConsoleSession session;
    private final ConsoleLogStream logStream;
    private final Logger logger;

    private final Object lock = new Object();
    private final AtomicBoolean fallbackInFlight = new AtomicBoolean();
    private boolean started;
    private boolean closed;
    private PluginScheduler.Handle batchTimer;
    private PluginScheduler.Handle fallbackTimer;

    public ConsoleService(
            PluginScheduler scheduler,
            Supplier<PluginSettings> settings,
            ServerTokenStore tokenStore,
            Supplier<EvosApiClient> api,
            ConsoleSession session,
            ConsoleLogStream logStream,
            Logger logger
    ) {
        this.scheduler = scheduler;
        this.settings = settings;
        this.tokenStore = tokenStore;
        this.api = api;
        this.session = session;
        this.logStream = logStream;
        this.logger = logger == null ? Logger.getAnonymousLogger() : logger;
        this.session.setFallbackAckSink(this::postFallbackAck);
    }

    public void start() {
        synchronized (lock) {
            if (started || closed) return;
            started = true;
        }
        session.start();
        if (logStream != null) {
            try {
                logStream.start();
            } catch (RuntimeException failure) {
                logger.log(Level.WARNING, "Console capture could not start: " + failure.getMessage());
            }
        }
        long batchMs;
        long fallbackMs;
        try {
            PluginSettings current = settings.get();
            batchMs = Math.max(50L, current.consoleBatchMs());
            fallbackMs = Math.max(1_000L, current.pollIntervalSeconds() * 1_000L);
        } catch (RuntimeException failure) {
            batchMs = 250L;
            fallbackMs = 5_000L;
        }
        try {
            if (logStream != null) {
                batchTimer = scheduler.runAsyncTimer(logStream::flush, batchMs, batchMs);
            }
            fallbackTimer = scheduler.runAsyncTimer(this::pollFallback, fallbackMs, fallbackMs);
        } catch (RuntimeException rejection) {
            logger.log(Level.FINE, "Console service timers could not start");
        }
    }

    public ConsoleSession session() {
        return session;
    }

    public ConsoleLogStream logStream() {
        return logStream;
    }

    /** Poll fallback: fetch console directives while the WebSocket is inactive. */
    public void pollFallback() {
        synchronized (lock) {
            if (!started || closed) return;
        }
        if (session.active()) return;
        if (!fallbackInFlight.compareAndSet(false, true)) return;
        String token = tokenStore.read().orElse(null);
        if (token == null || token.isBlank()) {
            fallbackInFlight.set(false);
            return;
        }
        EvosApiClient client = api.get();
        if (client == null) {
            fallbackInFlight.set(false);
            return;
        }
        Runnable request = () -> {
            try {
                ApiTypes.ConsolePollResponse response = client.pollConsole(
                        token, session.bootId(), session.lastAckedSeq(), session.leaseEpoch());
                if (response != null) applyFallback(response);
            } catch (ApiException exception) {
                logger.log(Level.FINE, "Console poll fallback failed with status "
                        + exception.status());
            } catch (IOException exception) {
                logger.log(Level.FINE, "Console poll fallback could not reach the API");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                logger.log(Level.FINE, "Console poll fallback failed: "
                        + failure.getClass().getSimpleName());
            } finally {
                fallbackInFlight.set(false);
            }
        };
        try {
            scheduler.runAsync(request);
        } catch (RuntimeException rejection) {
            if (!scheduler.isMainThread()) {
                request.run();
            } else {
                fallbackInFlight.set(false);
            }
        }
    }

    private void applyFallback(ApiTypes.ConsolePollResponse response) {
        if (response.leaseEpoch > 0L) session.acceptFallbackLease(response.leaseEpoch);
        if (response.ackedSeq != null) session.receiveFallbackAck(response.ackedSeq);
        if (response.rules != null && !response.rules.isEmpty()) {
            List<ConsoleProtocol.ConsoleRule> rules = new ArrayList<>();
            for (ApiTypes.ConsoleRuleDto dto : response.rules) {
                if (dto == null) continue;
                rules.add(new ConsoleProtocol.ConsoleRule(
                        dto.id, dto.pattern, dto.action, dto.enabled));
            }
            session.applyRules(rules);
        }
        if (response.commands == null) return;
        for (ApiTypes.ConsoleCommand command : response.commands) {
            if (command == null) continue;
            ConsoleProtocol.Frame frame = new ConsoleProtocol.Frame();
            frame.type = ConsoleProtocol.COMMAND;
            frame.bootId = command.bootId;
            frame.commandId = command.commandId;
            frame.command = command.command;
            frame.leaseEpoch = command.leaseEpoch;
            frame.issuedAt = command.issuedAt;
            session.receiveFallbackCommand(frame);
        }
    }

    private void postFallbackAck(ConsoleProtocol.Frame frame) {
        if (frame == null || session.active()) return;
        String token = tokenStore.read().orElse(null);
        if (token == null || token.isBlank()) return;
        EvosApiClient client = api.get();
        if (client == null) return;
        ApiTypes.ConsoleAck ack = new ApiTypes.ConsoleAck();
        ack.bootId = frame.bootId;
        ack.leaseEpoch = frame.leaseEpoch;
        ack.commandId = frame.commandId;
        ack.status = frame.status;
        ack.detail = frame.detail;
        ack.tier = frame.tier;
        ack.selector = frame.selector;
        ack.normalizedCommand = frame.normalizedCommand;
        Runnable send = () -> {
            try {
                client.postConsoleAck(token, ack);
            } catch (ApiException | IOException exception) {
                logger.log(Level.FINE, "Console ack fallback failed");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                logger.log(Level.FINE, "Console ack fallback failed");
            }
        };
        try {
            scheduler.runAsync(send);
        } catch (RuntimeException rejection) {
            if (!scheduler.isMainThread()) send.run();
        }
    }

    public void close() {
        PluginScheduler.Handle batch;
        PluginScheduler.Handle fallback;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            started = false;
            batch = batchTimer;
            fallback = fallbackTimer;
            batchTimer = null;
            fallbackTimer = null;
        }
        cancel(batch);
        cancel(fallback);
        if (logStream != null) {
            try {
                logStream.flush();
            } catch (RuntimeException ignored) {
                // Best effort during shutdown.
            }
            logStream.close();
        }
        session.close();
    }

    private static void cancel(PluginScheduler.Handle handle) {
        if (handle == null) return;
        try {
            handle.cancel();
        } catch (RuntimeException ignored) {
            // Best effort.
        }
    }
}
