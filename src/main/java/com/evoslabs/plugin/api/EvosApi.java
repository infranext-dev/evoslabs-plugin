package com.evoslabs.plugin.api;

import com.evoslabs.plugin.util.Json;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * The plugin's only network surface.
 *
 * Every call is a short HTTPS request, or explicit loopback HTTP for local
 * development (the backend never calls the server), carries the server token
 * as a bearer token, and has a hard timeout. All
 * methods are safe to call off the main thread.
 */
public final class EvosApi implements EvosApiClient {

    private final String baseUrl;
    private final String userAgent;
    private final HttpClient client;

    public EvosApi(String baseUrl, String pluginVersion) {
        this.baseUrl = ApiUrls.requireSafe(baseUrl);
        this.userAgent = "EvosLabs-Plugin/" + pluginVersion;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public ApiTypes.LinkResponse link(String code, String previousToken, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException {
        Payload body = new Payload();
        body.code = code;
        body.previousToken = previousToken;
        body.info = info;
        return post("/v1/servers/link", null, body, ApiTypes.LinkResponse.class);
    }

    public ApiTypes.PollResponse poll(String token, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException {
        Payload body = new Payload();
        body.info = info;
        return post("/v1/servers/poll", token, body, ApiTypes.PollResponse.class);
    }

    public ApiTypes.Snapshot snapshot(String token)
            throws ApiException, IOException, InterruptedException {
        return get("/v1/servers/snapshot", token, ApiTypes.Snapshot.class);
    }

    public List<ApiTypes.FileContent> files(String token, String snapshotId, List<String> paths)
            throws ApiException, IOException, InterruptedException {
        FilesPayload body = new FilesPayload();
        body.snapshotId = snapshotId;
        body.paths = paths;
        ApiTypes.FilesResponse response =
                post("/v1/servers/files", token, body, ApiTypes.FilesResponse.class);
        return response == null || response.files == null ? List.of() : response.files;
    }

    public void postResult(String token, String jobId, ApiTypes.SyncResult result)
            throws ApiException, IOException, InterruptedException {
        post("/v1/servers/jobs/" + jobId + "/result", token, result, Empty.class);
    }

    /** /evos sync: ask the backend to queue a job for this server. */
    public void requestSync(String token) throws ApiException, IOException, InterruptedException {
        post("/v1/servers/request-sync", token, new Object(), Empty.class);
    }

    /** /evos unlink: revoke this token server-side. */
    public void unlink(String token) throws ApiException, IOException, InterruptedException {
        post("/v1/servers/unlink", token, new Object(), Empty.class);
    }

    @Override
    public ApiTypes.ConsolePollResponse pollConsole(String token, String bootId,
                                                    long lastAckedSeq, long leaseEpoch)
            throws ApiException, IOException, InterruptedException {
        ConsolePollPayload body = new ConsolePollPayload();
        body.bootId = bootId;
        body.lastAckedSeq = lastAckedSeq;
        body.leaseEpoch = leaseEpoch;
        return post("/v1/servers/console/poll", token, body, ApiTypes.ConsolePollResponse.class);
    }

    @Override
    public void postConsoleAck(String token, ApiTypes.ConsoleAck ack)
            throws ApiException, IOException, InterruptedException {
        post("/v1/servers/console/ack", token, ack, Empty.class);
    }

    // ── plumbing ──────────────────────────────────────────────────────

    private <T> T get(String path, String token, Class<T> type)
            throws ApiException, IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("User-Agent", userAgent)
                .GET();
        return execute(builder, token, type);
    }

    private <T> T post(String path, String token, Object body, Class<T> type)
            throws ApiException, IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json; charset=utf-8")
                .header("User-Agent", userAgent)
                .POST(HttpRequest.BodyPublishers.ofString(
                        Json.gson().toJson(body), StandardCharsets.UTF_8));
        return execute(builder, token, type);
    }

    private <T> T execute(HttpRequest.Builder builder, String token, Class<T> type)
            throws ApiException, IOException, InterruptedException {
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response =
                client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            if (type == Empty.class || response.body() == null || response.body().isBlank()) {
                return null;
            }
            try {
                return Json.gson().fromJson(response.body(), type);
            } catch (JsonSyntaxException exception) {
                throw new IOException("The EvosLabs API returned malformed JSON", exception);
            }
        }
        ApiTypes.ErrorBody error = null;
        try {
            error = Json.gson().fromJson(response.body(), ApiTypes.ErrorBody.class);
        } catch (JsonSyntaxException ignored) {
            // A proxy or load balancer can answer with HTML; use the status.
        }
        String message = error != null && error.error != null
                ? error.error
                : "EvosLabs API request failed (HTTP " + status + ")";
        String code = error != null ? error.code : null;
        throw new ApiException(status, code, message);
    }

    @Override
    public void close() {
        client.close();
    }

    private static final class Payload {
        String code;
        String previousToken;
        ApiTypes.ServerInfo info;
    }

    private static final class FilesPayload {
        String snapshotId;
        List<String> paths;
    }

    private static final class ConsolePollPayload {
        String bootId;
        long lastAckedSeq;
        long leaseEpoch;
    }

    private static final class Empty {
    }
}
