package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiTypes;

import java.util.concurrent.CompletableFuture;

/** Boundary for claiming and running one sync job at a time. */
public interface JobRunner {
    boolean isRunning();

    RunResult run(String projectId, ApiTypes.JobRef job, String token);

    CompletableFuture<Void> close();

    enum RunResult {
        ACCEPTED,
        BUSY,
        CLOSED
    }
}
