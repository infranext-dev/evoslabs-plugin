package com.evoslabs.plugin.console;

import com.evoslabs.plugin.redact.Redactor;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Bounded console capture for the outbound WebSocket stream.
 *
 * <p>Lines are buffered only until the batch limit or the periodic flush.
 * Persisted drop rules are applied before buffering, plugin-internal loggers
 * are skipped to avoid a feedback loop, and lines pass through the in-plugin
 * redactor when one is configured.</p>
 */
public final class ConsoleLogStream extends Handler {
    private final Logger logger;
    private final ConsoleStateStore stateStore;
    private final Redactor redactor;
    private final Consumer<List<ConsoleProtocol.ConsoleLine>> sink;
    private final LongSupplier clock;
    private final int maxBatchLines;
    private final Object lock = new Object();
    private final List<ConsoleProtocol.ConsoleLine> pending = new ArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public ConsoleLogStream(Logger logger, ConsoleStateStore stateStore, Redactor redactor,
                            Consumer<List<ConsoleProtocol.ConsoleLine>> sink,
                            LongSupplier clock, int maxBatchLines) {
        this.logger = logger;
        this.stateStore = stateStore;
        this.redactor = redactor;
        this.sink = sink;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.maxBatchLines = Math.max(1, maxBatchLines);
        setLevel(Level.ALL);
    }

    public void start() {
        synchronized (lock) {
            if (closed.get() || started.get()) return;
            started.set(true);
            try {
                logger.addHandler(this);
            } catch (RuntimeException | Error failure) {
                started.set(false);
                throw failure;
            }
        }
    }

    public void stop() {
        synchronized (lock) {
            if (!started.get()) return;
            logger.removeHandler(this);
            started.set(false);
        }
    }

    @Override
    public void flush() {
        List<ConsoleProtocol.ConsoleLine> batch;
        synchronized (lock) {
            if (pending.isEmpty()) return;
            batch = List.copyOf(pending);
            pending.clear();
        }
        sink.accept(batch);
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed.get()) return;
            closed.set(true);
            if (started.get()) {
                started.set(false);
                logger.removeHandler(this);
            }
        }
    }

    @Override
    public void publish(LogRecord record) {
        if (record == null || closed.get()) return;
        String loggerName = record.getLoggerName();
        if (loggerName != null && loggerName.startsWith("com.evoslabs.plugin")) return;
        String message = format(record);
        String level = record.getLevel() == null ? "INFO" : record.getLevel().getName();
        if (stateStore != null && stateStore.isDropped(level, message, loggerName)) return;
        if (redactor != null) {
            try {
                String redacted = redactor.redact("console/logs", message).content().orElse(null);
                if (redacted == null) return;
                message = redacted;
            } catch (RuntimeException ignored) {
                // Redaction failure falls back to dropping the sensitive line.
                return;
            }
        }
        ConsoleProtocol.ConsoleLine line = new ConsoleProtocol.ConsoleLine(
                clock.getAsLong(), level, loggerName, message);
        boolean flushNow = false;
        synchronized (lock) {
            if (closed.get()) return;
            pending.add(line);
            if (pending.size() >= maxBatchLines) flushNow = true;
        }
        if (flushNow) flush();
    }

    private static String format(LogRecord record) {
        String message = record.getMessage();
        if (message == null) message = "";
        if (record.getParameters() != null && record.getParameters().length > 0) {
            try {
                message = MessageFormat.format(message, record.getParameters());
            } catch (IllegalArgumentException ignored) {
                // Keep the unformatted message.
            }
        }
        if (record.getThrown() != null) {
            message = message + " " + record.getThrown();
        }
        return message;
    }
}
