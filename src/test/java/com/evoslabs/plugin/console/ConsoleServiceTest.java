package com.evoslabs.plugin.console;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.config.PluginSettings;
import com.evoslabs.plugin.link.ServerTokenStore;
import com.evoslabs.plugin.testutil.FakeEvosApi;
import com.evoslabs.plugin.testutil.FakeScheduler;
import com.evoslabs.plugin.testutil.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConsoleServiceTest {

    @TempDir
    Path temp;

    private static final class ConsoleApi extends FakeEvosApi {
        ApiTypes.ConsolePollResponse response = new ApiTypes.ConsolePollResponse();
        final List<String> polls = new CopyOnWriteArrayList<>();
        final List<ApiTypes.ConsoleAck> acks = new CopyOnWriteArrayList<>();
        String lastToken;
        String lastBootId;
        long lastAcked;
        long lastLease;

        @Override
        public synchronized ApiTypes.ConsolePollResponse pollConsole(
                String token, String bootId, long lastAckedSeq, long leaseEpoch)
                throws ApiException, IOException, InterruptedException {
            lastToken = token;
            lastBootId = bootId;
            lastAcked = lastAckedSeq;
            lastLease = leaseEpoch;
            polls.add(bootId);
            return response;
        }

        @Override
        public synchronized void postConsoleAck(String token, ApiTypes.ConsoleAck ack)
                throws ApiException, IOException, InterruptedException {
            lastToken = token;
            acks.add(ack);
        }
    }

    private static final class NullTransport implements ConsoleTransport {
        @Override
        public void connect(URI uri, String token, Listener listener) {
            // Never opens: forces the poll fallback path.
        }
    }

    @Test
    void pollFallbackAppliesLeaseCommandsRulesAndAcksIdempotently() {
        MutableClock clock = new MutableClock(1000L);
        FakeScheduler scheduler = new FakeScheduler(clock);
        ServerTokenStore tokens = new ServerTokenStore(temp);
        try {
            tokens.write("fake-token");
        } catch (IOException exception) {
            throw new AssertionError(exception);
        }
        ConsoleApi api = new ConsoleApi();
        ConsoleStateStore store = new ConsoleStateStore(temp, Logger.getAnonymousLogger());
        AtomicInteger executions = new AtomicInteger();
        ConsoleCommandService commands = new ConsoleCommandService(
                store,
                classification -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(
                            ConsoleCommandService.Execution.ok("dispatched"));
                },
                null, clock::millis);
        PluginSettings settings = new PluginSettings(
                "https://api.example.test", "evoslabs", 5, 0L, 60_000L, true, "test");
        ConsoleSession session = new ConsoleSession(
                ConsoleUrls.consoleUri(settings.apiUrl()),
                () -> tokens.read().orElse(null),
                new NullTransport(), scheduler, store, commands,
                32, 15_000L, 250L, 50, Logger.getAnonymousLogger(), clock::millis);
        ConsoleLogStream logStream = new ConsoleLogStream(
                Logger.getAnonymousLogger(), store, null, session::submitLines,
                clock::millis, 50);
        ConsoleService service = new ConsoleService(
                scheduler, () -> settings, tokens, () -> api, session, logStream,
                Logger.getAnonymousLogger());
        service.start();

        ApiTypes.ConsoleCommand first = new ApiTypes.ConsoleCommand();
        first.commandId = "p1";
        first.command = "execute as @a run say hello";
        first.leaseEpoch = 4L;
        first.bootId = session.bootId();
        ApiTypes.ConsoleCommand duplicate = new ApiTypes.ConsoleCommand();
        duplicate.commandId = "p1";
        duplicate.command = "execute as @a run say hello";
        duplicate.leaseEpoch = 4L;
        duplicate.bootId = session.bootId();
        api.response.leaseEpoch = 4L;
        api.response.ackedSeq = 2L;
        api.response.commands = List.of(first, duplicate);
        ApiTypes.ConsoleRuleDto rule = new ApiTypes.ConsoleRuleDto();
        rule.id = "drop-noise";
        rule.pattern = "noise";
        rule.action = "drop";
        rule.enabled = true;
        api.response.rules = List.of(rule);

        service.pollFallback();
        scheduler.runAsyncTasks();
        scheduler.runAsyncTasks();

        assertEquals("fake-token", api.lastToken);
        assertEquals(session.bootId(), api.lastBootId);
        assertEquals(4L, session.leaseEpoch());
        assertEquals(1, executions.get(), "duplicate fallback command executed twice");
        assertEquals(2, api.acks.size());
        assertEquals(ConsoleProtocol.STATUS_OK, api.acks.get(0).status);
        assertEquals(ConsoleProtocol.STATUS_DUPLICATE, api.acks.get(1).status);
        assertEquals(3, api.acks.get(0).tier);
        assertEquals(Boolean.TRUE, api.acks.get(0).selector);
        assertEquals(1, store.rules().size());
        assertEquals(2L, session.lastAckedSeq());

        service.pollFallback();
        scheduler.runAsyncTasks();
        scheduler.runAsyncTasks();
        assertEquals(1, executions.get(), "replayed fallback poll executed twice");
        assertTrue(api.acks.size() >= 3);
        service.close();
    }
}
