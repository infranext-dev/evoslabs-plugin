package com.evoslabs.plugin.console;

import com.evoslabs.plugin.util.Json;
import com.evoslabs.plugin.util.PluginScheduler;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One boot's outbound WebSocket console session.
 *
 * <p>Owns the per-boot {@link #bootId()}, monotonic sequence numbers, bounded
 * outbound ring buffer, hello/lease handshake, heartbeat, console batching,
 * reconnect backfill, and inbound lease-fenced command dispatch. Network I/O
 * and timers run off the main thread; command dispatch is delegated to
 * {@link ConsoleCommandService}.</p>
 */
public final class ConsoleSession {

    public static final long INITIAL_RECONNECT_MS = 1_000L;
    public static final long MAX_RECONNECT_MS = 30_000L;
    public static final String BOOT_ID_HEADER = "bootId";

    private final String bootId;
    private final URI endpoint;
    private final Supplier<String> tokenSupplier;
    private final ConsoleTransport transport;
    private final PluginScheduler scheduler;
    private final ConsoleStateStore stateStore;
    private final ConsoleCommandService commands;
    private final OutboundRingBuffer outbound;
    private final long heartbeatMs;
    private final long batchMs;
    private final int batchLines;
    private final Logger logger;
    private final LongSupplier clock;

    private final Object lock = new Object();
    private final List<ConsoleProtocol.ConsoleLine> pendingLines = new ArrayList<>();

    private boolean started;
    private boolean closed;
    private long currentAttempt;
    private ConsoleTransport.Connection connection;
    private boolean helloAcked;
    private long leaseEpoch;
    private long reconnectDelayMs = INITIAL_RECONNECT_MS;
    private PluginScheduler.Handle heartbeatHandle;
    private PluginScheduler.Handle batchHandle;
    private PluginScheduler.Handle reconnectHandle;
    private long lastNetworkLog;
    private Consumer<ConsoleProtocol.Frame> fallbackAckSink;

    public ConsoleSession(
            URI endpoint,
            Supplier<String> tokenSupplier,
            ConsoleTransport transport,
            PluginScheduler scheduler,
            ConsoleStateStore stateStore,
            ConsoleCommandService commands,
            int ringCapacity,
            long heartbeatMs,
            long batchMs,
            int batchLines,
            Logger logger,
            LongSupplier clock
    ) {
        this.bootId = UUID.randomUUID().toString();
        this.endpoint = endpoint;
        this.tokenSupplier = tokenSupplier;
        this.transport = transport;
        this.scheduler = scheduler;
        this.stateStore = stateStore;
        this.commands = commands;
        this.outbound = new OutboundRingBuffer(ringCapacity);
        this.heartbeatMs = Math.max(1_000L, heartbeatMs);
        this.batchMs = Math.max(50L, batchMs);
        this.batchLines = Math.max(1, batchLines);
        this.logger = logger == null ? Logger.getAnonymousLogger() : logger;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    public String bootId() {
        return bootId;
    }

    public URI endpoint() {
        return endpoint;
    }

    public OutboundRingBuffer outboundBuffer() {
        return outbound;
    }

    public void setFallbackAckSink(Consumer<ConsoleProtocol.Frame> sink) {
        synchronized (lock) {
            this.fallbackAckSink = sink;
        }
    }

    public void start() {
        synchronized (lock) {
            if (started || closed) return;
            started = true;
        }
        try {
            heartbeatHandle = scheduler.runAsyncTimer(this::sendHeartbeat, heartbeatMs, heartbeatMs);
            batchHandle = scheduler.runAsyncTimer(this::flush, batchMs, batchMs);
        } catch (RuntimeException rejection) {
            // Timers can be resubmitted on reconnect attempts; initial
            // heartbeat/batch scheduling failures do not kill the session.
            log(Level.WARNING, "Console timers could not start: " + rejection.getMessage());
        }
        attemptConnect();
    }

    public boolean helloAcked() {
        synchronized (lock) {
            return helloAcked;
        }
    }

    public boolean active() {
        synchronized (lock) {
            return connection != null && helloAcked;
        }
    }

    public long leaseEpoch() {
        synchronized (lock) {
            return leaseEpoch;
        }
    }

    public long lastAckedSeq() {
        return outbound.ackedSeq();
    }

    /** Adds one console line to the pending batch; flushes at the line limit. */
    public void captureLine(ConsoleProtocol.ConsoleLine line) {
        if (line == null) return;
        boolean flushNow = false;
        synchronized (lock) {
            if (!started || closed) return;
            pendingLines.add(line);
            if (pendingLines.size() >= batchLines) flushNow = true;
        }
        if (flushNow) flush();
    }

    /** Enqueues an already-batched group of console lines as one frame. */
    public void submitLines(List<ConsoleProtocol.ConsoleLine> lines) {
        if (lines == null || lines.isEmpty()) return;
        ConsoleProtocol.Frame batch;
        synchronized (lock) {
            if (!started || closed) return;
            batch = new ConsoleProtocol.Frame();
            batch.type = ConsoleProtocol.CONSOLE_BATCH;
            batch.bootId = bootId;
            batch.leaseEpoch = leaseEpoch;
            batch.sentAt = clock.getAsLong();
            batch.lines = new ArrayList<>(lines);
            outbound.enqueue(batch, true);
            if (!helloAcked || connection == null) return;
            sendRaw(connection, batch);
        }
    }

    /** Flushes pending console lines as one sequenced batch frame. */
    public void flush() {
        ConsoleProtocol.Frame batch = null;
        synchronized (lock) {
            if (closed || pendingLines.isEmpty()) return;
            batch = new ConsoleProtocol.Frame();
            batch.type = ConsoleProtocol.CONSOLE_BATCH;
            batch.bootId = bootId;
            batch.leaseEpoch = leaseEpoch;
            batch.sentAt = clock.getAsLong();
            batch.lines = new ArrayList<>(pendingLines);
            pendingLines.clear();
            outbound.enqueue(batch, true);
            if (helloAcked && connection != null) {
                sendRaw(connection, batch);
                batch = null;
            }
        }
        // Retained frames are sent by hello_ack backfill when disconnected.
    }

    public void sendHeartbeat() {
        ConsoleProtocol.Frame frame;
        ConsoleTransport.Connection target;
        synchronized (lock) {
            if (!started || closed) return;
            target = connection;
            if (target == null || !helloAcked) return;
            frame = new ConsoleProtocol.Frame();
            frame.type = ConsoleProtocol.HEARTBEAT;
            frame.bootId = bootId;
            frame.leaseEpoch = leaseEpoch;
            frame.sentAt = clock.getAsLong();
            outbound.enqueue(frame, false);
        }
        sendRaw(target, frame);
    }

    /** Processes one inbound JSON frame. Exposed for transport and tests. */
    public void receiveText(String json) {
        if (json == null || json.isBlank()) return;
        ConsoleProtocol.Frame frame;
        try {
            frame = Json.gson().fromJson(json, ConsoleProtocol.Frame.class);
        } catch (RuntimeException exception) {
            log(Level.FINE, "Ignored malformed console frame");
            return;
        }
        if (frame == null) return;
        synchronized (lock) {
            handleFrame(frame);
        }
    }

    /** Applies a lease delivered by the HTTP poll fallback. */
    public boolean acceptFallbackLease(long epoch) {
        synchronized (lock) {
            if (epoch <= 0L || !stateStore.acceptLease(epoch)) return false;
            leaseEpoch = epoch;
            return true;
        }
    }

    /** Delivers one command frame from the HTTP poll fallback. */
    public void receiveFallbackCommand(ConsoleProtocol.Frame frame) {
        if (frame == null) return;
        synchronized (lock) {
            handleCommandFrame(frame);
        }
    }

    public void receiveFallbackAck(long ackedSeq) {
        outbound.acknowledge(ackedSeq);
    }

    public void applyRules(List<ConsoleProtocol.ConsoleRule> rules) {
        if (rules == null) return;
        stateStore.setRules(rules);
    }

    public void close() {
        ConsoleTransport.Connection target;
        PluginScheduler.Handle heartbeat;
        PluginScheduler.Handle batch;
        PluginScheduler.Handle reconnect;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            started = false;
            currentAttempt++;
            target = connection;
            connection = null;
            helloAcked = false;
            heartbeat = heartbeatHandle;
            batch = batchHandle;
            reconnect = reconnectHandle;
            heartbeatHandle = null;
            batchHandle = null;
            reconnectHandle = null;
        }
        cancel(heartbeat);
        cancel(batch);
        cancel(reconnect);
        if (target != null) {
            try {
                target.close();
            } catch (RuntimeException ignored) {
                // Closing is best effort.
            }
        }
    }

    // ── connection lifecycle ──────────────────────────────────────────

    private void attemptConnect() {
        long attempt;
        String token;
        synchronized (lock) {
            if (!started || closed || connection != null) return;
            attempt = ++currentAttempt;
            reconnectHandle = null;
        }
        try {
            token = tokenSupplier == null ? null : tokenSupplier.get();
        } catch (RuntimeException failure) {
            token = null;
        }
        if (token == null || token.isBlank()) {
            scheduleReconnect();
            return;
        }
        final long attemptId = attempt;
        final String bearer = token;
        ConsoleTransport.Listener listener = new ConsoleTransport.Listener() {
            @Override
            public void onOpen(ConsoleTransport.Connection opened) {
                boolean stale;
                synchronized (lock) {
                    stale = closed || attemptId != currentAttempt || connection != null;
                    if (!stale) {
                        connection = opened;
                        helloAcked = false;
                        cancel(reconnectHandle);
                        reconnectHandle = null;
                        sendHello();
                    }
                }
                if (stale) {
                    try {
                        opened.close();
                    } catch (RuntimeException ignored) {
                        // Stale connection is already unusable.
                    }
                }
            }

            @Override
            public void onText(String text) {
                if (attemptId != currentAttempt) {
                    synchronized (lock) {
                        if (attemptId != currentAttempt || closed) return;
                    }
                }
                receiveText(text);
            }

            @Override
            public void onClosed(String reason) {
                disconnect(attemptId, null);
            }

            @Override
            public void onError(Throwable failure) {
                disconnect(attemptId, failure);
            }
        };
        try {
            transport.connect(endpoint, bearer, listener);
        } catch (Throwable failure) {
            disconnect(attempt, failure);
        }
    }

    private void disconnect(long attemptId, Throwable failure) {
        ConsoleTransport.Connection target = null;
        synchronized (lock) {
            if (attemptId != currentAttempt) return;
            target = connection;
            connection = null;
            helloAcked = false;
        }
        if (target != null) {
            try {
                target.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        if (failure != null) {
            log(Level.FINE, "Console socket error: " + failure.getClass().getSimpleName());
        }
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        long delay;
        synchronized (lock) {
            if (!started || closed) return;
            if (reconnectHandle != null && !reconnectHandle.isCancelled()) return;
            delay = reconnectDelayMs;
            reconnectDelayMs = Math.min(MAX_RECONNECT_MS, reconnectDelayMs * 2L);
            try {
                reconnectHandle = scheduler.runAsyncLater(this::attemptConnect, delay);
            } catch (RuntimeException rejection) {
                reconnectHandle = null;
                log(Level.FINE, "Console reconnect could not be scheduled");
            }
        }
    }

    private void sendHello() {
        ConsoleTransport.Connection target = connection;
        if (target == null || closed) return;
        ConsoleProtocol.Frame hello = new ConsoleProtocol.Frame();
        hello.type = ConsoleProtocol.HELLO;
        hello.bootId = bootId;
        hello.seq = 0L;
        hello.leaseEpoch = leaseEpoch;
        hello.oldestRetainedSeq = outbound.oldestRetainedSeq();
        hello.nextSeq = outbound.nextAssignedSeq();
        hello.droppedFrames = outbound.droppedFrames();
        hello.sentAt = clock.getAsLong();
        sendRaw(target, hello);
    }

    // ── inbound frame handling (caller holds lock) ────────────────────

    private void handleFrame(ConsoleProtocol.Frame frame) {
        if (frame.type == null) return;
        switch (frame.type) {
            case ConsoleProtocol.HELLO_ACK -> handleHelloAck(frame);
            case ConsoleProtocol.ACK -> {
                long acked = frame.ackedSeq != null ? frame.ackedSeq : frame.seq;
                outbound.acknowledge(acked);
            }
            case ConsoleProtocol.PING -> {
                if (connection != null && helloAcked) {
                    ConsoleProtocol.Frame pong = new ConsoleProtocol.Frame();
                    pong.type = ConsoleProtocol.PONG;
                    pong.bootId = bootId;
                    pong.leaseEpoch = leaseEpoch;
                    pong.sentAt = clock.getAsLong();
                    outbound.enqueue(pong, false);
                    sendRaw(connection, pong);
                }
            }
            case ConsoleProtocol.COMMAND, "commands" -> {
                for (ConsoleProtocol.Frame command : ConsoleProtocol.commands(frame)) {
                    handleCommandFrame(command);
                }
            }
            case "rules" -> {
                if (frame.rules != null) stateStore.setRules(frame.rules);
            }
            default -> {
                // hello_ack, heartbeat_ack, pong and future types are ignored.
            }
        }
    }

    private void handleHelloAck(ConsoleProtocol.Frame frame) {
        if (frame.bootId != null && !bootId.equals(frame.bootId)) return;
        long offered = frame.leaseEpoch;
        if (offered <= 0L || !stateStore.acceptLease(offered)) {
            log(Level.WARNING, "Console handshake lease rejected");
            disconnect(currentAttempt, new IllegalStateException("stale lease"));
            return;
        }
        leaseEpoch = offered;
        helloAcked = true;
        reconnectDelayMs = INITIAL_RECONNECT_MS;
        ConsoleTransport.Connection target = connection;
        if (target == null) return;
        // Reconnect backfill preserves original bootId and sequence numbers.
        sendBackfill(target);
    }

    private void sendBackfill(ConsoleTransport.Connection target) {
        List<ConsoleProtocol.Frame> retained = outbound.retainedFrames();
        for (ConsoleProtocol.Frame frame : retained) {
            if (connection != target) return;
            sendRaw(target, frame);
        }
    }

    private void handleCommandFrame(ConsoleProtocol.Frame command) {
        if (command.bootId != null && !bootId.equals(command.bootId)) {
            rejectCommand(command, ConsoleProtocol.STATUS_REJECTED_BOOT,
                    "command boot id does not match this session");
            return;
        }
        if (command.leaseEpoch <= 0L || leaseEpoch <= 0L
                || command.leaseEpoch != leaseEpoch) {
            rejectCommand(command, ConsoleProtocol.STATUS_REJECTED_LEASE,
                    "command lease epoch is not active");
            return;
        }
        ConsoleCommandService.CommandRequest request = new ConsoleCommandService.CommandRequest(
                command.commandId, command.command, command.leaseEpoch);
        commands.handle(request, bootId, leaseEpoch, outcome -> {
            synchronized (lock) {
                sendCommandAck(command.commandId, outcome.status(), outcome.detail(),
                        outcome.tier(), outcome.selector(), outcome.normalizedCommand());
            }
        });
    }

    private void rejectCommand(ConsoleProtocol.Frame command, String status, String detail) {
        if (command.commandId == null || command.commandId.isBlank()) return;
        sendCommandAck(command.commandId, status, detail,
                CommandClassifier.TIER_DESTRUCTIVE, false, "");
    }

    private void sendCommandAck(String commandId, String status, String detail,
                                int tier, boolean selector, String normalizedCommand) {
        ConsoleProtocol.Frame ack = new ConsoleProtocol.Frame();
        ack.type = ConsoleProtocol.COMMAND_ACK;
        ack.bootId = bootId;
        ack.leaseEpoch = leaseEpoch;
        ack.commandId = commandId;
        ack.status = status;
        ack.detail = detail;
        ack.tier = tier;
        ack.selector = selector;
        ack.normalizedCommand = normalizedCommand;
        ack.sentAt = clock.getAsLong();
        outbound.enqueue(ack, true);
        boolean sent = false;
        if (helloAcked && connection != null) {
            sendRaw(connection, ack);
            sent = true;
        }
        if (!sent && fallbackAckSink != null) {
            try {
                fallbackAckSink.accept(ack);
            } catch (RuntimeException ignored) {
                // The ack remains in the ring for WS reconnect backfill.
            }
        }
    }

    private void sendRaw(ConsoleTransport.Connection target, ConsoleProtocol.Frame frame) {
        try {
            target.sendText(Json.gson().toJson(frame));
        } catch (RuntimeException failure) {
            log(Level.FINE, "Console send failed: " + failure.getClass().getSimpleName());
        }
    }

    private void cancel(PluginScheduler.Handle handle) {
        if (handle == null) return;
        try {
            handle.cancel();
        } catch (RuntimeException ignored) {
            // Cancellation is best effort during shutdown.
        }
    }

    private void log(Level level, String message) {
        long now = clock.getAsLong();
        if (level.intValue() < Level.WARNING.intValue()
                && now - lastNetworkLog < 60_000L) {
            return;
        }
        lastNetworkLog = now;
        logger.log(level, message);
    }
}
