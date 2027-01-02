package com.evoslabs.plugin.api;

import java.io.IOException;
import java.util.List;

/** The API surface used by plugin services, with no network implementation details. */
public interface EvosApiClient extends AutoCloseable {

    ApiTypes.LinkResponse link(String code, String previousToken, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException;

    /**
     * Heartbeat and job pickup. {@code info} may be null when server state is
     * unchanged, so the backend keeps its stored server info.
     */
    ApiTypes.PollResponse poll(String token, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException;

    ApiTypes.Snapshot snapshot(String token) throws ApiException, IOException, InterruptedException;

    List<ApiTypes.FileContent> files(String token, String snapshotId, List<String> paths)
            throws ApiException, IOException, InterruptedException;

    void postResult(String token, String jobId, ApiTypes.SyncResult result)
            throws ApiException, IOException, InterruptedException;

    void requestSync(String token) throws ApiException, IOException, InterruptedException;

    void unlink(String token) throws ApiException, IOException, InterruptedException;

    /**
     * HTTP poll fallback for console commands while the outbound WebSocket is
     * not active. Implementations that do not support it return null.
     */
    default ApiTypes.ConsolePollResponse pollConsole(String token, String bootId,
                                                     long lastAckedSeq, long leaseEpoch)
            throws ApiException, IOException, InterruptedException {
        return null;
    }

    /** HTTP acknowledgement fallback while the outbound WebSocket is down. */
    default void postConsoleAck(String token, ApiTypes.ConsoleAck ack)
            throws ApiException, IOException, InterruptedException {
        // Optional fallback.
    }

    @Override
    void close();
}
