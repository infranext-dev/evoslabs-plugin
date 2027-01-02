package com.evoslabs.plugin.console;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OutboundRingBufferTest {

    private static ConsoleProtocol.Frame frame(String type) {
        ConsoleProtocol.Frame frame = new ConsoleProtocol.Frame();
        frame.type = type;
        return frame;
    }

    @Test
    void sequenceIsMonotonicAndAckPrunesUpToWatermark() {
        OutboundRingBuffer buffer = new OutboundRingBuffer(8);
        long a = buffer.enqueue(frame("a"), true);
        long heartbeat = buffer.enqueue(frame("heartbeat"), false);
        long b = buffer.enqueue(frame("b"), true);
        assertEquals(1L, a);
        assertEquals(2L, heartbeat);
        assertEquals(3L, b);
        assertEquals(List.of(1L, 3L), buffer.retainedFrames().stream().map(f -> f.seq).toList());

        buffer.acknowledge(1L);
        assertEquals(List.of(3L), buffer.retainedFrames().stream().map(f -> f.seq).toList());
        assertEquals(1L, buffer.ackedSeq());
        buffer.acknowledge(2L);
        assertEquals(1, buffer.size(), "heartbeat ack must not drop a higher retained frame");
        buffer.acknowledge(3L);
        assertEquals(0, buffer.size());
        assertEquals(4L, buffer.oldestRetainedSeq());
    }

    @Test
    void overflowDropsOldestAndReportsGapAndOldestRetained() {
        OutboundRingBuffer buffer = new OutboundRingBuffer(2);
        for (int i = 0; i < 4; i++) buffer.enqueue(frame("batch-" + i), true);
        assertEquals(2, buffer.size());
        assertEquals(2L, buffer.droppedFrames());
        assertTrue(buffer.hasGap());
        assertEquals(3L, buffer.oldestRetainedSeq());
        assertEquals(5L, buffer.nextAssignedSeq());
        List<Long> seqs = buffer.retainedFrames().stream().map(f -> f.seq).toList();
        assertEquals(List.of(3L, 4L), seqs);
    }

    @Test
    void ackBelowWatermarkDoesNotMoveBackwards() {
        OutboundRingBuffer buffer = new OutboundRingBuffer(4);
        buffer.enqueue(frame("a"), true);
        buffer.enqueue(frame("b"), true);
        buffer.acknowledge(2L);
        buffer.acknowledge(1L);
        assertEquals(2L, buffer.ackedSeq());
        assertEquals(0, buffer.size());
    }
}
