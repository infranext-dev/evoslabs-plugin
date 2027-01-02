package com.evoslabs.plugin.console;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JDK HttpClient WebSocket transport. Outbound only; the bearer token is sent
 * in the handshake {@code Authorization} header and never in the URL.
 */
public final class JdkConsoleTransport implements ConsoleTransport {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_MESSAGE_CHARS = 256 * 1024;

    @Override
    public void connect(URI uri, String token, Listener listener) {
        AtomicBoolean finished = new AtomicBoolean();
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        WebSocket.Builder builder = client.newWebSocketBuilder()
                .connectTimeout(CONNECT_TIMEOUT);
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        WebSocket.Listener socketListener = new WebSocket.Listener() {
            private final StringBuilder text = new StringBuilder();
            private volatile JdkConnection connection;

            @Override
            public void onOpen(WebSocket webSocket) {
                connection = new JdkConnection(webSocket, client, listener);
                listener.onOpen(connection);
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                if (text.length() + data.length() > MAX_MESSAGE_CHARS) {
                    text.setLength(0);
                    if (connection != null) connection.close();
                    return null;
                }
                text.append(data);
                if (last) {
                    String message = text.toString();
                    text.setLength(0);
                    try {
                        listener.onText(message);
                    } catch (RuntimeException ignored) {
                        // A malformed frame must not kill the socket reader.
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                if (finished.compareAndSet(false, true)) {
                    listener.onClosed(reason == null ? "" : reason);
                }
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                if (finished.compareAndSet(false, true)) {
                    listener.onError(error);
                }
            }
        };

        CompletableFuture<WebSocket> opening;
        try {
            opening = builder.buildAsync(uri, socketListener);
        } catch (RuntimeException failure) {
            listener.onError(failure);
            return;
        }
        opening.whenComplete((webSocket, failure) -> {
            if (failure != null && finished.compareAndSet(false, true)) {
                listener.onError(failure);
            }
        });
    }

    private static final class JdkConnection implements Connection {
        private final WebSocket webSocket;
        private final HttpClient client;
        private final Listener listener;
        private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);
        private final AtomicBoolean closed = new AtomicBoolean();

        private JdkConnection(WebSocket webSocket, HttpClient client, Listener listener) {
            this.webSocket = webSocket;
            this.client = client;
            this.listener = listener;
        }

        @Override
        public synchronized void sendText(String text) {
            if (closed.get()) return;
            String payload = text == null ? "" : text;
            tail = tail.handle((ignored, error) -> null)
                    .thenCompose(ignored -> webSocket.sendText(payload, true))
                    .exceptionally(failure -> {
                        if (closed.compareAndSet(false, true)) {
                            client.close();
                            listener.onError(failure);
                        }
                        return null;
                    });
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye")
                        .orTimeout(2, TimeUnit.SECONDS)
                        .whenComplete((ignored, failure) -> {
                            webSocket.abort();
                            client.close();
                        });
            } catch (RuntimeException exception) {
                webSocket.abort();
                client.close();
            }
        }
    }
}
