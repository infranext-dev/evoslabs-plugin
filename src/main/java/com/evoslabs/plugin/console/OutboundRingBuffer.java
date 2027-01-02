package com.evoslabs.plugin.console;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded in-memory ring of unacknowledged outbound frames for one boot.
 *
 * <p>Each retained frame keeps its original sequence number so reconnect
 * backfill stays idempotent for the backend. When the ring is full the oldest
 * retained frame is dropped and counted as a gap; the next handshake reports
 * the oldest retained sequence and the dropped count.</p>
 */
public final class OutboundRingBuffer {

    private final int capacity;
    private final ArrayDeque<ConsoleProtocol.Frame> retained = new ArrayDeque<>();
    private long nextSeq = 1L;
    private long ackedSeq = 0L;
    private long droppedFrames = 0L;

    public OutboundRingBuffer(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
    }

    public synchronized long nextSeq() {
        return nextSeq;
    }

    /**
     * Assigns the next sequence number to the frame and optionally retains it
     * for backfill. Control-only frames (hello, heartbeat) are sent sequenced
     * but not retained.
     */
    public synchronized long enqueue(ConsoleProtocol.Frame frame, boolean retain) {
        if (frame == null) throw new IllegalArgumentException("frame is required");
        long seq = nextSeq++;
        frame.seq = seq;
        if (!retain) return seq;
        retained.addLast(frame);
        while (retained.size() > capacity) {
            retained.removeFirst();
            droppedFrames++;
        }
        return seq;
    }

    /** Removes every retained frame with {@code seq <= ackedSeq}. */
    public synchronized void acknowledge(long seq) {
        if (seq > ackedSeq) ackedSeq = seq;
        while (!retained.isEmpty() && retained.peekFirst().seq <= ackedSeq) {
            retained.removeFirst();
        }
    }

    /** Retained frames in original sequence order, for reconnect backfill. */
    public synchronized List<ConsoleProtocol.Frame> retainedFrames() {
        return List.copyOf(new ArrayList<>(retained));
    }

    public synchronized int size() {
        return retained.size();
    }

    public int capacity() {
        return capacity;
    }

    public synchronized long ackedSeq() {
        return ackedSeq;
    }

    public synchronized long droppedFrames() {
        return droppedFrames;
    }

    public synchronized boolean hasGap() {
        return droppedFrames > 0L;
    }

    /**
     * Sequence number of the oldest frame still available for backfill. When
     * nothing is retained this is the next sequence to be assigned.
     */
    public synchronized long oldestRetainedSeq() {
        ConsoleProtocol.Frame first = retained.peekFirst();
        return first == null ? nextSeq : first.seq;
    }

    public synchronized long nextAssignedSeq() {
        return nextSeq;
    }
}
