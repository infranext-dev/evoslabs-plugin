package com.evoslabs.plugin.log;

import org.bukkit.Bukkit;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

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

    private final List<Line> lines = Collections.synchronizedList(new ArrayList<>());

    public ConsoleCapture() {
        setLevel(Level.WARNING);
    }

    public void start() {
        Bukkit.getLogger().addHandler(this);
    }

    public void stop() {
        Bukkit.getLogger().removeHandler(this);
    }

    public List<Line> lines() {
        synchronized (lines) {
            return List.copyOf(lines);
        }
    }

    @Override
    public void publish(LogRecord record) {
        if (record == null || !isLoggable(record)) return;
        if (lines.size() >= MAX_LINES) return;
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
        lines.add(new Line(record.getLevel(), message, record.getLoggerName()));
    }

    @Override
    public void flush() {
        // No buffering below this handler.
    }

    @Override
    public void close() {
        stop();
    }

    public record Line(Level level, String message, String logger) {
    }
}
