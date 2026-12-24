package com.evoslabs.plugin.sync;

import com.evoslabs.plugin.api.ApiTypes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncPlannerTest {

    private static final String SKRIPT = "2.17.1";

    @Test
    void aFreshProjectWritesAndLoadsEverything() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"), file("b.sk", "bbb"));
        SyncState state = new SyncState();

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of(), Set.of(), SKRIPT, false);

        assertEquals(2, plan.write().size());
        assertEquals(Set.of("a.sk", "b.sk"), plan.reload());
        assertTrue(plan.backups().isEmpty());
        assertFalse(plan.noOp());
    }

    @Test
    void anUnchangedCleanFileIsNotTouched() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "aaa");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "aaa"), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.noOp());
        assertEquals(List.of("a.sk"), plan.unchanged());
    }

    @Test
    void changedContentIsWrittenAndReloaded() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "new"));
        SyncState state = state("a.sk", "old", "old");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "old"), Set.of("a.sk"), SKRIPT, false);

        assertEquals(1, plan.write().size());
        assertEquals(Set.of("a.sk"), plan.reload());
        assertTrue(plan.backups().isEmpty());
    }

    @Test
    void aFailedLoadRetriesWithoutRewriting() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "old");
        state.files.get("a.sk").status = "failed";

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "aaa"), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.write().isEmpty());
        assertEquals(Set.of("a.sk"), plan.reload());
    }

    @Test
    void aScriptMissingFromSkriptMemoryIsReloadedEvenWhenHashesMatch() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "aaa");

        // A restart cleared Skript's memory but kept the state file.
        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "aaa"), Set.of(), SKRIPT, false);

        assertTrue(plan.write().isEmpty());
        assertEquals(Set.of("a.sk"), plan.reload());
    }

    @Test
    void aDeletedProjectFileIsDeletedAndUnloaded() {
        ApiTypes.Snapshot snapshot = snapshot();
        SyncState state = state("gone.sk", "old", "old");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("gone.sk", "old"), Set.of("gone.sk"), SKRIPT, false);

        assertEquals(List.of("gone.sk"), plan.delete());
        assertEquals(Set.of("gone.sk"), plan.unload());
    }

    @Test
    void filesThePluginNeverManagedAreNeverDeleted() {
        ApiTypes.Snapshot snapshot = snapshot(file("ours.sk", "aaa"));
        SyncState state = state("ours.sk", "aaa", "aaa");

        // The disk map only contains files the plugin knows about. A user's
        // own script is not in the state and must not appear anywhere.
        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("ours.sk", "aaa"), Set.of("ours.sk"), SKRIPT, false);

        assertTrue(plan.delete().isEmpty());
        assertTrue(plan.noOp());
    }

    @Test
    void anUntrackedCollisionIsBackedUpBeforeWriting() {
        ApiTypes.Snapshot snapshot = snapshot(file("mine.sk", "workspace"));
        SyncState state = new SyncState();

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("mine.sk", "server-edit"), Set.of(), SKRIPT, false);

        assertTrue(plan.backups().contains("mine.sk"));
        assertEquals(1, plan.write().size());
    }

    @Test
    void aLocalEditOfATrackedFileIsBackedUp() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "workspace"));
        SyncState state = state("a.sk", "workspace", "workspace");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "hand-edit"), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.backups().contains("a.sk"));
        assertEquals(1, plan.write().size());
    }

    @Test
    void aLocalEditThatAlreadyMatchesTheWorkspaceIsNotRewritten() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "same"));
        SyncState state = state("a.sk", "old", "old");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "same"), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.write().isEmpty());
        assertTrue(plan.backups().isEmpty());
        assertEquals(Set.of("a.sk"), plan.reload());
    }

    @Test
    void aRemovalWithALocalEditIsBackedUpBeforeDeletion() {
        ApiTypes.Snapshot snapshot = snapshot();
        SyncState state = state("gone.sk", "old", "old");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("gone.sk", "edited"), Set.of("gone.sk"), SKRIPT, false);

        assertTrue(plan.backups().contains("gone.sk"));
        assertEquals(List.of("gone.sk"), plan.delete());
    }

    @Test
    void aSkriptVersionChangeForcesAFullReloadOfManagedScripts() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"), file("b.sk", "bbb"));
        SyncState state = state("a.sk", "aaa", "aaa");
        state.files.put("b.sk", fileState("bbb", "bbb"));
        state.skriptVersion = "2.16.2";

        SyncPlanner.Plan plan = plan(snapshot, state,
                Map.of("a.sk", "aaa", "b.sk", "bbb"), Set.of("a.sk", "b.sk"), SKRIPT, false);

        assertTrue(plan.fullReload());
        assertEquals(Set.of("a.sk", "b.sk"), plan.reload());
        assertTrue(plan.write().isEmpty());
        assertTrue(plan.unchanged().isEmpty());
    }

    @Test
    void forceFullReloadReloadsEverythingWithoutRewriting() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "aaa");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "aaa"), Set.of("a.sk"), SKRIPT, true);

        assertTrue(plan.fullReload());
        assertEquals(Set.of("a.sk"), plan.reload());
        assertTrue(plan.write().isEmpty());
    }

    @Test
    void legacySkriptTrustsLoadedHashesBecauseItCannotListLoadedScripts() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "aaa");

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of("a.sk", "aaa"), null, SKRIPT, false);

        assertTrue(plan.reload().isEmpty());
        assertEquals(List.of("a.sk"), plan.unchanged());

        state.files.get("a.sk").loadedHash = "older";
        SyncPlanner.Plan retry = plan(snapshot, state, Map.of("a.sk", "aaa"), null, SKRIPT, false);
        assertEquals(Set.of("a.sk"), retry.reload());
    }

    @Test
    void aLargeChangedSetBecomesOneFullReload() {
        SyncState state = new SyncState();
        state.skriptVersion = SKRIPT;
        java.util.List<ApiTypes.FileEntry> files = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            files.add(file("f" + i + ".sk", "hash-" + i));
            state.files.put("f" + i + ".sk", fileState("old-" + i, "old-" + i));
        }
        ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
        snapshot.snapshotId = "snapshot";
        snapshot.files = files;
        Map<String, String> disk = new LinkedHashMap<>();
        for (int i = 0; i < 12; i++) disk.put("f" + i + ".sk", "old-" + i);

        SyncPlanner.Plan plan = plan(snapshot, state, disk, Set.of(), SKRIPT, false);

        assertTrue(plan.fullReload());
        assertEquals(12, plan.reload().size());
        assertEquals(12, plan.write().size());
    }

    @ParameterizedTest
    @CsvSource({
            "4, 4, false",
            "5, 5, false",
            "6, 6, true",
            "6, 10, true"
    })
    void majorityChangedBoundaries(int changed, int remote, boolean expectedFullReload) {
        SyncPlanner.Plan plan = changedCountPlan(changed, remote);

        assertEquals(changed, plan.write().size());
        assertEquals(expectedFullReload, plan.fullReload());
        if (expectedFullReload) {
            assertEquals(remote, plan.reload().size());
        } else {
            assertEquals(changed, plan.reload().size());
            assertEquals(remote - changed, plan.unchanged().size());
        }
    }

    @Test
    void firstSyncWithNoRecordedSkriptVersionFullReloads() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = new SyncState();

        SyncPlanner.Plan plan = plan(snapshot, state, Map.of(), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.fullReload());
        assertEquals(Set.of("a.sk"), plan.reload());
    }

    @Test
    void nullSkriptVersionOnExistingStateFullReloads() {
        ApiTypes.Snapshot snapshot = snapshot(file("a.sk", "aaa"));
        SyncState state = state("a.sk", "aaa", "aaa");
        state.skriptVersion = null;

        SyncPlanner.Plan plan = plan(
                snapshot, state, Map.of("a.sk", "aaa"), Set.of("a.sk"), SKRIPT, false);

        assertTrue(plan.fullReload());
        assertEquals(Set.of("a.sk"), plan.reload());
        assertTrue(plan.write().isEmpty());
    }

    private SyncPlanner.Plan changedCountPlan(int changed, int remote) {
        ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
        snapshot.snapshotId = "snapshot";
        snapshot.files = new ArrayList<>();
        SyncState state = new SyncState();
        state.skriptVersion = SKRIPT;
        Map<String, String> disk = new LinkedHashMap<>();
        Set<String> loaded = new LinkedHashSet<>();

        for (int i = 0; i < remote; i++) {
            String path = "f" + i + ".sk";
            String remoteHash = "new-" + i;
            String previousHash = i < changed ? "old-" + i : remoteHash;
            snapshot.files.add(file(path, remoteHash));
            state.files.put(path, fileState(previousHash, previousHash));
            disk.put(path, previousHash);
            loaded.add(path);
        }
        return plan(snapshot, state, disk, loaded, SKRIPT, false);
    }

    private SyncPlanner.Plan plan(
            ApiTypes.Snapshot snapshot,
            SyncState state,
            Map<String, String> disk,
            Set<String> loaded,
            String skriptVersion,
            boolean force
    ) {
        return SyncPlanner.plan(snapshot, state, disk, loaded, skriptVersion, force);
    }

    private SyncState state(String path, String written, String loaded) {
        SyncState state = new SyncState();
        state.skriptVersion = SKRIPT;
        state.files.put(path, fileState(written, loaded));
        return state;
    }

    private SyncState.FileState fileState(String written, String loaded) {
        SyncState.FileState file = new SyncState.FileState();
        file.writtenHash = written;
        file.loadedHash = loaded;
        return file;
    }

    private ApiTypes.Snapshot snapshot(ApiTypes.FileEntry... files) {
        ApiTypes.Snapshot snapshot = new ApiTypes.Snapshot();
        snapshot.snapshotId = "snapshot";
        snapshot.files = List.of(files);
        return snapshot;
    }

    private ApiTypes.FileEntry file(String path, String hash) {
        ApiTypes.FileEntry file = new ApiTypes.FileEntry();
        file.path = path;
        file.sha256 = hash;
        file.size = hash.length();
        file.revision = 1;
        return file;
    }
}
