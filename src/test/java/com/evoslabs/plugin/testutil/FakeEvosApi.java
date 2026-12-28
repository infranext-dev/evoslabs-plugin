package com.evoslabs.plugin.testutil;

import com.evoslabs.plugin.api.ApiException;
import com.evoslabs.plugin.api.ApiTypes;
import com.evoslabs.plugin.api.EvosApiClient;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** A no-network, subclassable API fake with configurable responses and call records. */
public class FakeEvosApi implements EvosApiClient {

    private final ArrayDeque<ApiTypes.PollResponse> pollResponses = new ArrayDeque<>();
    private final List<PostedResult> postResultCalls = new ArrayList<>();

    private ApiTypes.PollResponse pollResponse = defaultPollResponse();
    private ApiTypes.Snapshot snapshot = defaultSnapshot();
    private ApiTypes.LinkResponse linkResponse = defaultLinkResponse();
    private List<ApiTypes.FileContent> files = List.of();

    private int linkCount;
    private int pollCount;
    private int snapshotCount;
    private int filesCount;
    private int requestSyncCount;
    private int unlinkCount;
    private boolean closed;

    private String lastLinkCode;
    private String lastPreviousToken;
    private ApiTypes.ServerInfo lastLinkInfo;
    private String lastPollToken;
    private ApiTypes.ServerInfo lastPollInfo;
    private String lastSnapshotToken;
    private String lastFilesToken;
    private String lastFilesSnapshotId;
    private List<String> lastFilesPaths = List.of();
    private String lastRequestSyncToken;
    private String lastUnlinkToken;

    @Override
    public synchronized ApiTypes.LinkResponse link(
            String code, String previousToken, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException {
        linkCount++;
        lastLinkCode = code;
        lastPreviousToken = previousToken;
        lastLinkInfo = info;
        return linkResponse;
    }

    @Override
    public synchronized ApiTypes.PollResponse poll(String token, ApiTypes.ServerInfo info)
            throws ApiException, IOException, InterruptedException {
        pollCount++;
        lastPollToken = token;
        lastPollInfo = info;
        return pollResponses.isEmpty() ? pollResponse : pollResponses.removeFirst();
    }

    @Override
    public synchronized ApiTypes.Snapshot snapshot(String token)
            throws ApiException, IOException, InterruptedException {
        snapshotCount++;
        lastSnapshotToken = token;
        return snapshot;
    }

    @Override
    public synchronized List<ApiTypes.FileContent> files(
            String token, String snapshotId, List<String> paths)
            throws ApiException, IOException, InterruptedException {
        filesCount++;
        lastFilesToken = token;
        lastFilesSnapshotId = snapshotId;
        lastFilesPaths = paths == null ? List.of() : List.copyOf(paths);
        return List.copyOf(files);
    }

    @Override
    public synchronized void postResult(String token, String jobId, ApiTypes.SyncResult result)
            throws ApiException, IOException, InterruptedException {
        postResultCalls.add(new PostedResult(token, jobId, result));
    }

    @Override
    public synchronized void requestSync(String token)
            throws ApiException, IOException, InterruptedException {
        requestSyncCount++;
        lastRequestSyncToken = token;
    }

    @Override
    public synchronized void unlink(String token)
            throws ApiException, IOException, InterruptedException {
        unlinkCount++;
        lastUnlinkToken = token;
    }

    @Override
    public synchronized void close() {
        closed = true;
    }

    public synchronized void setPollResponse(ApiTypes.PollResponse response) {
        pollResponse = Objects.requireNonNull(response, "response");
    }

    public synchronized void enqueuePollResponse(ApiTypes.PollResponse response) {
        pollResponses.addLast(Objects.requireNonNull(response, "response"));
    }

    public synchronized void setSnapshot(ApiTypes.Snapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    public synchronized void setLinkResponse(ApiTypes.LinkResponse response) {
        linkResponse = Objects.requireNonNull(response, "response");
    }

    public synchronized void setFiles(List<ApiTypes.FileContent> files) {
        this.files = List.copyOf(Objects.requireNonNull(files, "files"));
    }

    public synchronized int linkCount() {
        return linkCount;
    }

    public synchronized int pollCount() {
        return pollCount;
    }

    public synchronized int snapshotCount() {
        return snapshotCount;
    }

    public synchronized int filesCount() {
        return filesCount;
    }

    public synchronized int postResultCount() {
        return postResultCalls.size();
    }

    public synchronized int requestSyncCount() {
        return requestSyncCount;
    }

    public synchronized int unlinkCount() {
        return unlinkCount;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized String lastLinkCode() {
        return lastLinkCode;
    }

    public synchronized String lastPreviousToken() {
        return lastPreviousToken;
    }

    public synchronized ApiTypes.ServerInfo lastLinkInfo() {
        return lastLinkInfo;
    }

    public synchronized String lastPollToken() {
        return lastPollToken;
    }

    public synchronized ApiTypes.ServerInfo lastPollInfo() {
        return lastPollInfo;
    }

    public synchronized String lastSnapshotToken() {
        return lastSnapshotToken;
    }

    public synchronized String lastFilesToken() {
        return lastFilesToken;
    }

    public synchronized String lastFilesSnapshotId() {
        return lastFilesSnapshotId;
    }

    public synchronized List<String> lastFilesPaths() {
        return lastFilesPaths;
    }

    public synchronized String lastRequestSyncToken() {
        return lastRequestSyncToken;
    }

    public synchronized String lastUnlinkToken() {
        return lastUnlinkToken;
    }

    public synchronized List<PostedResult> postResultCalls() {
        return List.copyOf(postResultCalls);
    }

    public synchronized List<ApiTypes.SyncResult> postedResults() {
        List<ApiTypes.SyncResult> results = new ArrayList<>();
        for (PostedResult call : postResultCalls) results.add(call.result());
        return List.copyOf(results);
    }

    public record PostedResult(String token, String jobId, ApiTypes.SyncResult result) {
    }

    private static ApiTypes.PollResponse defaultPollResponse() {
        ApiTypes.PollResponse response = new ApiTypes.PollResponse();
        response.projectId = "project";
        response.manifest = new ApiTypes.Manifest();
        return response;
    }

    private static ApiTypes.Snapshot defaultSnapshot() {
        ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
        snapshot.snapshotId = "snapshot";
        snapshot.manifest = new ApiTypes.Manifest();
        return snapshot;
    }

    private static ApiTypes.LinkResponse defaultLinkResponse() {
        ApiTypes.LinkResponse response = new ApiTypes.LinkResponse();
        response.token = "fake-token";
        response.project = new ApiTypes.Project();
        response.project.name = "project";
        return response;
    }
}
