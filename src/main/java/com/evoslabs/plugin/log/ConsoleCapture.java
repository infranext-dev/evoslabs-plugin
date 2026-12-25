package com.evoslabs.plugin.log;

import org.bukkit.Bukkit;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Captures console warnings and errors while a reload runs.
 *
 * Skript logs through {@link Bukkit#getLogger()}; a JUL handler sees those
 * records even when Skript loads scripts on its async loader threads, where a
 * thread-local Skript log handler cannot. The buffer is bounded because a
 * broken script can log in a loop.
 */
public final class ConsoleCapture extends Handler {

    private static final int MAX_LINES = 400;

    private final Logger logger;
    private final Object lifecycleLock = new Object();
    private final Object linesLock = new Object();
    private final List<Line> lines = new ArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    public ConsoleCapture() {
        this(Bukkit.getLogger());
    }

    public ConsoleCapture(Logger logger) {
        this.logger = logger;
        setLevel(Level.WARNING);
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (closed.get() || started.get()) return;
            started.set(true);
            try {
                logger.addHandler(this);
            } catch (RuntimeException | Error exception) {
                started.set(false);
                throw exception;
            }
        }
    }

    public void stop() {
        synchronized (lifecycleLock) {
            if (!started.get()) return;
            logger.removeHandler(this);
            started.set(false);
        }
    }

    public List<Line> lines() {
        synchronized (linesLock) {
            return List.copyOf(lines);
        }
    }

    @Override
    public void publish(LogRecord record) {
        if (record == null || !isLoggable(record)) return;
        String message = record.getMessage();
        if (message == null) message = "";
        if (record.getParameters() != null && record.getParameters().length > 0) {
            try {
                message = MessageFormat.format(message, record.getParameters());
            } catch (IllegalArgumentException ignored) {
                // Keep the unformatted message rather than losing the line.
            }
        }
        if (record.getThrown() != null) {
            message = message + " " + record.getThrown();
        }
        Line line = new Line(record.getLevel(), message, record.getLoggerName());
        synchronized (linesLock) {
            if (closed.get() || lines.size() >= MAX_LINES) return;
            lines.add(line);
        }
    }

    @Override
    public void flush() {
        // No buffering below this handler.
    }

    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (closed.get()) return;
            synchronized (linesLock) {
                closed.set(true);
            }
            if (started.get()) {
                started.set(false);
                logger.removeHandler(this);
            }
        }
    }

    public record Line(Level level, String message, String logger) {
    }
}
