package com.evoslabs.plugin.console;

import java.util.ArrayList;
import java.util.List;

/**
 * Wire frames for the outbound WebSocket console.
 *
 * <p>Field names are stable wire names. Frames are JSON objects parsed with
 * Gson; unknown fields are ignored so the backend can add fields safely.
 * Every frame carries the plugin {@code bootId}; sequenced frames also carry a
 * monotonically increasing per-boot {@code seq}. The handshake ({@code hello})
 * uses {@code seq = 0} so retained backfill frames keep their original order
 * and sequence numbers after reconnect.</p>
 */
public final class ConsoleProtocol {

    public static final String HELLO = "hello";
    public static final String HELLO_ACK = "hello_ack";
    public static final String HEARTBEAT = "heartbeat";
    public static final String CONSOLE_BATCH = "console_batch";
    public static final String COMMAND = "command";
    public static final String COMMAND_ACK = "command_ack";
    public static final String ACK = "ack";
    public static final String PING = "ping";
    public static final String PONG = "pong";

    public static final String STATUS_OK = "ok";
    public static final String STATUS_DENIED = "denied";
    public static final String STATUS_ERROR = "error";
    public static final String STATUS_DUPLICATE = "duplicate";
    public static final String STATUS_REJECTED_LEASE = "rejected_lease";
    public static final String STATUS_REJECTED_BOOT = "rejected_boot";
    public static final String STATUS_REJECTED = "rejected";

    private ConsoleProtocol() {
    }

    public static final class Frame {
        public String type;
        public String bootId;
        public long seq;
        public long leaseEpoch;

        /** Handshake/backfill bookkeeping. */
        public Long oldestRetainedSeq;
        public Long nextSeq;
        public Long droppedFrames;
        public Long sentAt;

        /** Console batch entries. */
        public List<ConsoleLine> lines;

        /** Inbound command fields. */
        public String commandId;
        public String command;
        public Long issuedAt;
        public List<Frame> commands;

        /** Command acknowledgement fields. */
        public String status;
        public String detail;
        public Integer tier;
        public Boolean selector;
        public String normalizedCommand;

        /** Server acknowledgement of an outbound sequence number. */
        public Long ackedSeq;

        /** Rule updates delivered by the backend. */
        public List<ConsoleRule> rules;
    }

    public static final class ConsoleLine {
        public long timestamp;
        public String level;
        public String logger;
        public String message;

        public ConsoleLine() {
        }

        public ConsoleLine(long timestamp, String level, String logger, String message) {
            this.timestamp = timestamp;
            this.level = level;
            this.logger = logger;
            this.message = message;
        }
    }

    public static final class ConsoleRule {
        public String id;
        public String pattern;
        public String action = "drop";
        public boolean enabled = true;

        public ConsoleRule() {
        }

        public ConsoleRule(String id, String pattern, String action, boolean enabled) {
            this.id = id;
            this.pattern = pattern;
            this.action = action;
            this.enabled = enabled;
        }
    }

    public static Frame commandFrame(String bootId, String commandId, String command,
                                     long leaseEpoch, long issuedAt) {
        Frame frame = new Frame();
        frame.type = COMMAND;
        frame.bootId = bootId;
        frame.commandId = commandId;
        frame.command = command;
        frame.leaseEpoch = leaseEpoch;
        frame.issuedAt = issuedAt;
        return frame;
    }

    public static List<Frame> commands(Frame frame) {
        List<Frame> out = new ArrayList<>();
        if (frame == null) return out;
        if (frame.commands != null) {
            for (Frame nested : frame.commands) {
                if (nested == null) continue;
                if (nested.type == null) nested.type = COMMAND;
                if (nested.bootId == null) nested.bootId = frame.bootId;
                if (nested.leaseEpoch == 0L) nested.leaseEpoch = frame.leaseEpoch;
                out.add(nested);
            }
        }
        if (frame.commandId != null || frame.command != null) {
            out.add(frame);
        }
        return out;
    }
}
