package com.evoslabs.plugin.console;

import java.net.URI;

/** Outbound WebSocket transport boundary, injectable for deterministic tests. */
public interface ConsoleTransport {

    /**
     * Starts one outbound connection attempt. The listener is notified exactly
     * once for open, then for close or error; connection failures arrive via
     * {@link Listener#onError(Throwable)}.
     */
    void connect(URI uri, String token, Listener listener);

    interface Listener {
        void onOpen(Connection connection);

        void onText(String text);

        void onClosed(String reason);

        void onError(Throwable failure);
    }

    interface Connection {
        void sendText(String text);

        void close();
    }
}
