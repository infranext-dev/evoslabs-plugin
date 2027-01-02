package com.evoslabs.plugin.console;

import com.evoslabs.plugin.testutil.FakeScheduler;
import com.evoslabs.plugin.testutil.MutableClock;
import com.evoslabs.plugin.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleSessionTest {

    @TempDir
    Path temp;

    private static final class FakeTransport implements ConsoleTransport {
        final List<Listener> listeners = new ArrayList<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        String lastToken;
        URI lastUri;
        boolean connectionClosed;
        int connectCalls;

        @Override
        public void connect(URI uri, String token, Listener listener) {
            connectCalls++;
            lastUri = uri;
            lastToken = token;
            listeners.add(listener);
        }

        Listener last() {
            return listeners.get(listeners.size() - 1);
        }

        void open() {
            connectionClosed = false;
            Connection connection = new Connection() {
                @Override
                public void sendText(String text) {
                    if (connectionClosed) throw new IllegalStateException("closed");
                    sent.add(text);
                }

                @Override
                public void close() {
                    connectionClosed = true;
                }
            };
            last().onOpen(connection);
        }

        void push(String json) {
            last().onText(json);
        }

        void push(Listener listener, String json) {
            listener.onText(json);
        }

        List<ConsoleProtocol.Frame> frames() {
            List<ConsoleProtocol.Frame> out = new ArrayList<>();
            for (String json : sent) {
                out.add(Json.gson().fromJson(json, ConsoleProtocol.Frame.class));
            }
            return out;
        }
    }

    private static final class Fixture {
        final MutableClock clock = new MutableClock(1000L);
        final FakeScheduler scheduler = new FakeScheduler(clock);
        final FakeTransport transport = new FakeTransport();
        final ConsoleStateStore store;
        final AtomicInteger executions = new AtomicInteger();
        final List<ConsoleProtocol.Frame> fallbackAcks = new ArrayList<>();
        final ConsoleSession session;

        Fixture(Path temp, int ringCapacity, long heartbeatMs, long batchMs, int batchLines) {
            store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
            ConsoleCommandService commands = new ConsoleCommandService(
                    store,
                    classification -> {
                        executions.incrementAndGet();
                        return CompletableFuture.completedFuture(
                                ConsoleCommandService.Execution.ok("dispatched"));
                    },
                    null, clock::millis);
            session = new ConsoleSession(
                    URI.create("wss://api.example.test/v1/servers/console"),
                    () -> "token",
                    transport, scheduler, store, commands,
                    ringCapacity, heartbeatMs, batchMs, batchLines,
                    Logger.getAnonymousLogger(), clock::millis);
            session.setFallbackAckSink(fallbackAcks::add);
        }
    }

    private static String helloAck(String bootId, long leaseEpoch) {
        ConsoleProtocol.Frame frame = new ConsoleProtocol.Frame();
        frame.type = ConsoleProtocol.HELLO_ACK;
        frame.bootId = bootId;
        frame.leaseEpoch = leaseEpoch;
        return Json.gson().toJson(frame);
    }

    private static String command(String bootId, String id, String text, long leaseEpoch) {
        return Json.gson().toJson(ConsoleProtocol.commandFrame(bootId, id, text, leaseEpoch, 1L));
    }

    @Test
    void helloHeartbeatAndBatchingCarryBootIdAndSequence() {
        Fixture f = new Fixture(temp, 16, 1_000L, 10_000L, 2);
        f.session.start();
        assertEquals("token", f.transport.lastToken);
        f.transport.open();
        List<ConsoleProtocol.Frame> frames = f.transport.frames();
        assertEquals(1, frames.size());
        ConsoleProtocol.Frame hello = frames.get(0);
        assertEquals(ConsoleProtocol.HELLO, hello.type);
        assertEquals(f.session.bootId(), hello.bootId);
        assertEquals(0L, hello.seq);
        assertNotNull(hello.oldestRetainedSeq);
        assertNotNull(hello.droppedFrames);

        f.transport.push(helloAck(f.session.bootId(), 7L));
        assertTrue(f.session.helloAcked());
        assertEquals(7L, f.session.leaseEpoch());

        ConsoleProtocol.ConsoleLine line = new ConsoleProtocol.ConsoleLine(1L, "INFO", "Server", "a");
        ConsoleProtocol.ConsoleLine line2 = new ConsoleProtocol.ConsoleLine(2L, "INFO", "Server", "b");
        f.session.captureLine(line);
        assertTrue(f.transport.frames().stream().noneMatch(fr -> ConsoleProtocol.CONSOLE_BATCH.equals(fr.type)));
        f.session.captureLine(line2);
        List<ConsoleProtocol.Frame> afterBatch = f.transport.frames();
        ConsoleProtocol.Frame batch = afterBatch.stream()
                .filter(fr -> ConsoleProtocol.CONSOLE_BATCH.equals(fr.type)).findFirst().orElseThrow();
        assertEquals(1L, batch.seq);
        assertEquals(2, batch.lines.size());
        assertEquals(f.session.bootId(), batch.bootId);
        assertEquals(7L, batch.leaseEpoch);

        f.scheduler.advanceTime(1_000L);
        f.scheduler.runAsyncTasks();
        ConsoleProtocol.Frame heartbeat = f.transport.frames().stream()
                .filter(fr -> ConsoleProtocol.HEARTBEAT.equals(fr.type)).findFirst().orElseThrow();
        assertEquals(2L, heartbeat.seq);
        assertEquals(f.session.bootId(), heartbeat.bootId);
        assertEquals(7L, heartbeat.leaseEpoch);
        assertTrue(heartbeat.sentAt >= 2_000L);
    }

    @Test
    void reconnectBackfillsOriginalSequencesAndReportsRingGap() {
        Fixture f = new Fixture(temp, 2, 60_000L, 60_000L, 1);
        f.session.start();
        // Disconnected: batches stay in the bounded ring and the oldest drops.
        for (int i = 0; i < 3; i++) {
            f.session.captureLine(new ConsoleProtocol.ConsoleLine(i, "INFO", "Server", "line-" + i));
        }
        assertEquals(2, f.session.outboundBuffer().size());
        assertEquals(1L, f.session.outboundBuffer().droppedFrames());
        assertTrue(f.transport.sent.isEmpty(), "nothing can be sent before hello");

        f.transport.open();
        ConsoleProtocol.Frame hello = f.transport.frames().get(0);
        assertEquals(2L, hello.oldestRetainedSeq);
        assertEquals(1L, hello.droppedFrames);
        assertEquals(4L, hello.nextSeq);

        f.transport.push(helloAck(f.session.bootId(), 5L));
        List<ConsoleProtocol.Frame> afterHello = f.transport.frames();
        List<ConsoleProtocol.Frame> backfill = afterHello.stream()
                .filter(fr -> ConsoleProtocol.CONSOLE_BATCH.equals(fr.type)).toList();
        assertEquals(List.of(2L, 3L), backfill.stream().map(fr -> fr.seq).toList());
        for (ConsoleProtocol.Frame frame : backfill) {
            assertEquals(f.session.bootId(), frame.bootId);
            assertEquals("line-" + (frame.seq - 1), frame.lines.get(0).message);
        }

        int sentBeforeDisconnect = f.transport.sent.size();
        ConsoleTransport.Listener oldListener = f.transport.last();
        oldListener.onClosed("drop");
        f.scheduler.advanceTime(1_000L);
        f.scheduler.runAsyncTasks();
        assertEquals(2, f.transport.connectCalls);
        f.transport.open();
        ConsoleProtocol.Frame secondHello = f.transport.frames().get(sentBeforeDisconnect);
        assertEquals(ConsoleProtocol.HELLO, secondHello.type);
        assertEquals(2L, secondHello.oldestRetainedSeq);
        assertEquals(1L, secondHello.droppedFrames);
        f.transport.push(helloAck(f.session.bootId(), 6L));
        List<ConsoleProtocol.Frame> rebackfill = f.transport.frames().subList(
                sentBeforeDisconnect + 1, f.transport.frames().size());
        assertEquals(List.of(2L, 3L), rebackfill.stream()
                .filter(fr -> ConsoleProtocol.CONSOLE_BATCH.equals(fr.type))
                .map(fr -> fr.seq).toList());

        f.transport.push(Json.gson().toJson(ackFrame(f.session.bootId(), 3L)));
        assertEquals(3L, f.session.lastAckedSeq());
        assertEquals(0, f.session.outboundBuffer().size());
    }

    private static ConsoleProtocol.Frame ackFrame(String bootId, long ackedSeq) {
        ConsoleProtocol.Frame frame = new ConsoleProtocol.Frame();
        frame.type = ConsoleProtocol.ACK;
        frame.bootId = bootId;
        frame.ackedSeq = ackedSeq;
        return frame;
    }

    @Test
    void duplicateLateAndWrongBootFramesNeverDoubleExecute() {
        Fixture f = new Fixture(temp, 32, 60_000L, 60_000L, 10);
        f.session.start();
        f.transport.open();
        f.transport.push(helloAck(f.session.bootId(), 7L));

        f.transport.push(command(f.session.bootId(), "c1", "op Steve", 7L));
        assertEquals(1, f.executions.get());
        f.transport.push(command(f.session.bootId(), "c1", "op Steve", 7L));
        assertEquals(1, f.executions.get(), "duplicate command frame executed twice");

        f.transport.push(command(f.session.bootId(), "c2", "say hi", 6L));
        f.transport.push(command("other-boot", "c3", "say hi", 7L));
        assertEquals(1, f.executions.get(), "stale lease or wrong boot executed");

        List<ConsoleProtocol.Frame> acks = f.transport.frames().stream()
                .filter(fr -> ConsoleProtocol.COMMAND_ACK.equals(fr.type)).toList();
        assertEquals(List.of(ConsoleProtocol.STATUS_OK, ConsoleProtocol.STATUS_DUPLICATE,
                        ConsoleProtocol.STATUS_REJECTED_LEASE, ConsoleProtocol.STATUS_REJECTED_BOOT),
                acks.stream().map(fr -> fr.status).toList());
        assertEquals("c1", acks.get(0).commandId);
        assertEquals(3, acks.get(0).tier);

        // Reconnect with a new lease: frames from the old connection or old lease stay dead.
        ConsoleTransport.Listener oldListener = f.transport.last();
        oldListener.onClosed("network");
        f.scheduler.advanceTime(1_000L);
        f.scheduler.runAsyncTasks();
        f.transport.open();
        f.transport.push(helloAck(f.session.bootId(), 8L));
        int executionsBefore = f.executions.get();
        f.transport.push(oldListener, command(f.session.bootId(), "c4", "say hi", 8L));
        assertEquals(executionsBefore, f.executions.get(), "late frame on old socket executed");
        f.transport.push(command(f.session.bootId(), "c4", "say hi", 7L));
        assertEquals(executionsBefore, f.executions.get(), "old lease frame executed");
        f.transport.push(command(f.session.bootId(), "c4", "say hi", 8L));
        assertEquals(executionsBefore + 1, f.executions.get());
    }

    @Test
    void pollFallbackLeaseAndCommandShareDedupeWithWebSocket() {
        Fixture f = new Fixture(temp, 32, 60_000L, 60_000L, 10);
        f.session.start();
        assertTrue(f.session.acceptFallbackLease(4L));
        assertEquals(4L, f.session.leaseEpoch());
        ConsoleProtocol.Frame c1 = ConsoleProtocol.commandFrame(
                f.session.bootId(), "fallback-1", "say hi", 4L, 1L);
        f.session.receiveFallbackCommand(c1);
        assertEquals(1, f.executions.get());
        assertEquals(1, f.fallbackAcks.size());
        assertEquals(ConsoleProtocol.STATUS_OK, f.fallbackAcks.get(0).status);

        f.session.receiveFallbackCommand(c1);
        assertEquals(1, f.executions.get());
        assertEquals(2, f.fallbackAcks.size());
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, f.fallbackAcks.get(1).status);

        f.transport.open();
        f.transport.push(helloAck(f.session.bootId(), 4L));
        f.transport.push(command(f.session.bootId(), "fallback-1", "say hi", 4L));
        assertEquals(1, f.executions.get(), "WS duplicate of fallback command executed");
        f.session.close();
        assertFalse(f.session.helloAcked());
    }

    @Test
    void unlinkedSessionWaitsAndReconnectsWithoutToken() {
        Fixture f = new Fixture(temp, 8, 60_000L, 60_000L, 5);
        java.util.concurrent.atomic.AtomicReference<String> token =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        ConsoleCommandService commands = new ConsoleCommandService(
                store, c -> CompletableFuture.completedFuture(
                ConsoleCommandService.Execution.ok("ok")), null, f.clock::millis);
        ConsoleSession session = new ConsoleSession(
                URI.create("wss://api.example.test/v1/servers/console"),
                token::get, f.transport, f.scheduler, store, commands,
                8, 60_000L, 60_000L, 5, Logger.getAnonymousLogger(), f.clock::millis);
        session.start();
        assertEquals(0, f.transport.connectCalls);
        token.set("late-token");
        f.scheduler.advanceTime(1_000L);
        f.scheduler.runAsyncTasks();
        assertEquals(1, f.transport.connectCalls);
        assertEquals("late-token", f.transport.lastToken);
        session.close();
    }
}
