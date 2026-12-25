"""Contract tests for the plugin-local loopback mock backend (scripts/live_mock_backend.py).

These tests exercise the mock through its real HTTP wire surface (the seven
EvosApi routes) and its driver methods, exactly as scripts/live_verify.py will.
They run against an in-process server bound to 127.0.0.1 on an ephemeral port.

Covered contract (Task 9 brief Step 1 / rulings A2, A3, A10):
  - link fingerprint validation
  - single-use pairing codes (mint_pairing_code) and previous-token revocation
  - bearer authentication (missing / unknown / revoked token)
  - snapshot hashes (sha256/size/revision match set_files content)
  - stale snapshot rejection (HTTP 409, ErrorBody.code == "stale_snapshot")
  - one-job claiming (a queued job is delivered exactly once)
  - result recording (postResult)
  - request-sync event recording
  - unlink revocation
  - token-only-hash evidence (raw tokens/codes never recorded; only SHA-256)

Run from the repository root:
    python3 -m unittest scripts/test_live_mock_backend.py -v

Expected: RED before scripts/live_mock_backend.py exists, then PASS after.
"""

import hashlib
import json
import os
import sys
import unittest
import urllib.error
import urllib.request

SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, SCRIPTS_DIR)

import live_mock_backend  # noqa: E402  (RED until the mock is implemented)

LiveMockBackend = live_mock_backend.LiveMockBackend

TIMEOUT_SECONDS = 10

# A valid ServerInfo fingerprint as the plugin's ServerFingerprint.capture sends.
VALID_INFO = {
    "name": "Paper",
    "fork": "Paper",
    "mcVersion": "1.21",
    "skriptVersion": "2.9.0",
    "pluginVersion": "0.1.0-SNAPSHOT",
    "addons": ["EvosLabs", "Skript"],
}


def _sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def http_json(method, url, body=None, token=None):
    """One HTTP JSON request. Returns (status, parsed-json-or-None)."""
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Accept", "application/json")
    if data is not None:
        req.add_header("Content-Type", "application/json; charset=utf-8")
    if token is not None:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT_SECONDS) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw.strip() else None)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8")
        return exc.code, (json.loads(raw) if raw.strip() else None)


class LiveMockBackendContractTest(unittest.TestCase):
    """Each test gets a fresh mock on a fresh ephemeral loopback port."""

    def setUp(self):
        self.mock = LiveMockBackend()
        self.mock.start()
        self.base = self.mock.base_url

    def tearDown(self):
        self.mock.stop()

    # ── helpers ──────────────────────────────────────────────────────

    def link(self, code=None, info=None, previous_token=None):
        if code is None:
            code = self.mock.mint_pairing_code()
        body = {"code": code, "previousToken": previous_token,
                "info": info if info is not None else VALID_INFO}
        return http_json("POST", self.base + "/v1/servers/link", body=body)

    def link_ok(self, **kwargs):
        status, payload = self.link(**kwargs)
        self.assertEqual(200, status, "link failed: %r" % (payload,))
        self.assertIn("token", payload)
        return payload

    # ── loopback / ephemeral bind ────────────────────────────────────

    def test_binds_loopback_ephemeral_port(self):
        self.assertTrue(self.base.startswith("http://127.0.0.1:"))
        self.assertNotEqual(0, self.mock.port)

    # ── link fingerprint validation ──────────────────────────────────

    def test_link_accepts_valid_fingerprint(self):
        status, payload = self.link()
        self.assertEqual(200, status)
        self.assertIn("token", payload)
        self.assertIn("serverId", payload)
        self.assertIn("project", payload)

    def test_link_rejects_missing_mc_version(self):
        bad = dict(VALID_INFO)
        bad["mcVersion"] = ""
        status, payload = self.link(info=bad)
        self.assertEqual(400, status)
        self.assertIn("error", payload)

    def test_link_rejects_missing_fork(self):
        bad = dict(VALID_INFO)
        bad.pop("fork", None)
        status, payload = self.link(info=bad)
        self.assertEqual(400, status)

    def test_link_rejects_missing_plugin_version(self):
        bad = dict(VALID_INFO)
        bad["pluginVersion"] = None
        status, payload = self.link(info=bad)
        self.assertEqual(400, status)

    # ── single-use pairing codes ─────────────────────────────────────

    def test_pairing_code_is_single_use(self):
        code = self.mock.mint_pairing_code()
        status1, _ = self.link(code=code)
        self.assertEqual(200, status1)
        status2, payload2 = self.link(code=code)
        self.assertNotEqual(200, status2, "reused pairing code was accepted")
        self.assertIn("error", payload2)

    def test_unknown_pairing_code_rejected(self):
        status, payload = self.link(code="not-a-real-code-0000")
        self.assertNotEqual(200, status)
        self.assertIn("error", payload)

    def test_minted_codes_are_distinct(self):
        codes = {self.mock.mint_pairing_code() for _ in range(8)}
        self.assertEqual(8, len(codes))

    # ── previous-token revocation on re-link ─────────────────────────

    def test_relink_revokes_previous_token(self):
        first = self.link_ok()
        old_token = first["token"]
        # Re-link presenting the previous token.
        second = self.link_ok(previous_token=old_token)
        self.assertNotEqual(old_token, second["token"])
        # The previous token is now revoked.
        self.assertIn(_sha256(old_token), self.mock.revoked())
        # And it no longer authenticates.
        status, _ = http_json("POST", self.base + "/v1/servers/poll",
                              body={"info": VALID_INFO}, token=old_token)
        self.assertEqual(401, status)

    # ── bearer authentication ────────────────────────────────────────

    def test_poll_requires_bearer_token(self):
        status, _ = http_json("POST", self.base + "/v1/servers/poll",
                              body={"info": VALID_INFO}, token=None)
        self.assertEqual(401, status)

    def test_poll_rejects_unknown_token(self):
        status, _ = http_json("POST", self.base + "/v1/servers/poll",
                              body={"info": VALID_INFO}, token="bogus-token")
        self.assertEqual(401, status)

    def test_snapshot_requires_bearer_token(self):
        status, _ = http_json("GET", self.base + "/v1/servers/snapshot", token=None)
        self.assertEqual(401, status)

    def test_valid_token_authenticates(self):
        token = self.link_ok()["token"]
        status, payload = http_json("POST", self.base + "/v1/servers/poll",
                                    body={"info": VALID_INFO}, token=token)
        self.assertEqual(200, status)
        self.assertIn("projectId", payload)

    # ── snapshot hashes ──────────────────────────────────────────────

    def test_snapshot_hashes_match_content(self):
        token = self.link_ok()["token"]
        content = "on load:\n    broadcast \"hi\"\n"
        self.mock.set_files({"scripts/hello.sk": content})
        status, snap = http_json("GET", self.base + "/v1/servers/snapshot", token=token)
        self.assertEqual(200, status)
        self.assertIn("snapshotId", snap)
        files = snap["files"]
        self.assertEqual(1, len(files))
        entry = files[0]
        self.assertEqual("scripts/hello.sk", entry["path"])
        self.assertEqual(_sha256(content), entry["sha256"])
        self.assertEqual(len(content.encode("utf-8")), entry["size"])
        self.assertIn("revision", entry)

    # ── stale snapshot rejection (A3) ────────────────────────────────

    def test_stale_snapshot_returns_409_code(self):
        token = self.link_ok()["token"]
        self.mock.set_files({"a.sk": "one"})
        _, snap1 = http_json("GET", self.base + "/v1/servers/snapshot", token=token)
        stale_id = snap1["snapshotId"]
        # Change the files, invalidating the earlier snapshot.
        self.mock.set_files({"a.sk": "two"})
        status, payload = http_json(
            "POST", self.base + "/v1/servers/files",
            body={"snapshotId": stale_id, "paths": ["a.sk"]}, token=token)
        self.assertEqual(409, status)
        self.assertEqual("stale_snapshot", payload.get("code"))
        self.assertIn("error", payload)

    def test_current_snapshot_files_succeed(self):
        token = self.link_ok()["token"]
        self.mock.set_files({"a.sk": "content-a"})
        _, snap = http_json("GET", self.base + "/v1/servers/snapshot", token=token)
        status, payload = http_json(
            "POST", self.base + "/v1/servers/files",
            body={"snapshotId": snap["snapshotId"], "paths": ["a.sk"]}, token=token)
        self.assertEqual(200, status)
        files = payload["files"]
        self.assertEqual(1, len(files))
        self.assertEqual("a.sk", files[0]["path"])
        self.assertEqual("content-a", files[0]["content"])
        self.assertEqual(_sha256("content-a"), files[0]["sha256"])

    # ── one-job claiming ─────────────────────────────────────────────

    def test_queued_job_delivered_exactly_once(self):
        token = self.link_ok()["token"]
        self.mock.queue_job_on_request_sync("job-1")
        # First poll claims the job.
        _, poll1 = http_json("POST", self.base + "/v1/servers/poll",
                             body={"info": VALID_INFO}, token=token)
        self.assertIsNotNone(poll1.get("job"))
        self.assertEqual("job-1", poll1["job"]["id"])
        # Second poll: the same job is NOT redelivered.
        _, poll2 = http_json("POST", self.base + "/v1/servers/poll",
                             body={"info": VALID_INFO}, token=token)
        self.assertIsNone(poll2.get("job"))

    def test_two_jobs_delivered_one_at_a_time(self):
        token = self.link_ok()["token"]
        self.mock.queue_job_on_request_sync("job-1")
        self.mock.queue_job_on_request_sync("job-2")
        _, p1 = http_json("POST", self.base + "/v1/servers/poll",
                          body={"info": VALID_INFO}, token=token)
        _, p2 = http_json("POST", self.base + "/v1/servers/poll",
                          body={"info": VALID_INFO}, token=token)
        _, p3 = http_json("POST", self.base + "/v1/servers/poll",
                          body={"info": VALID_INFO}, token=token)
        self.assertEqual("job-1", p1["job"]["id"])
        self.assertEqual("job-2", p2["job"]["id"])
        self.assertIsNone(p3.get("job"))

    # ── result recording ─────────────────────────────────────────────

    def test_result_recording(self):
        token = self.link_ok()["token"]
        self.mock.queue_job_on_request_sync("job-9")
        result = {
            "ok": True, "startedAt": 1, "finishedAt": 2, "durationMs": 1,
            "scripts": [{"path": "a.sk", "status": "loaded"}],
            "errors": [], "warnings": [],
            "reloaded": True, "fullReload": False,
            "mcVersion": "1.21", "skriptVersion": "2.9.0",
            "pluginVersion": "0.1.0-SNAPSHOT",
        }
        status, _ = http_json("POST", self.base + "/v1/servers/jobs/job-9/result",
                              body=result, token=token)
        self.assertEqual(200, status)
        recorded = self.mock.results()
        self.assertEqual(1, len(recorded))
        self.assertEqual("job-9", recorded[0]["jobId"])
        self.assertTrue(recorded[0]["result"]["ok"])

    # ── request-sync ─────────────────────────────────────────────────

    def test_request_sync_records_event(self):
        token = self.link_ok()["token"]
        status, _ = http_json("POST", self.base + "/v1/servers/request-sync",
                              body={}, token=token)
        self.assertEqual(200, status)
        events = self.mock.request_events()
        self.assertEqual(1, len(events))

    def test_request_sync_requires_auth(self):
        status, _ = http_json("POST", self.base + "/v1/servers/request-sync",
                              body={}, token=None)
        self.assertEqual(401, status)

    # ── unlink revocation ────────────────────────────────────────────

    def test_unlink_revokes_token(self):
        token = self.link_ok()["token"]
        status, _ = http_json("POST", self.base + "/v1/servers/unlink",
                              body={}, token=token)
        self.assertEqual(200, status)
        self.assertIn(_sha256(token), self.mock.revoked())
        # The revoked token no longer authenticates.
        status2, _ = http_json("POST", self.base + "/v1/servers/poll",
                               body={"info": VALID_INFO}, token=token)
        self.assertEqual(401, status2)

    # ── poll events recorded ─────────────────────────────────────────

    def test_poll_events_recorded(self):
        token = self.link_ok()["token"]
        http_json("POST", self.base + "/v1/servers/poll",
                  body={"info": VALID_INFO}, token=token)
        events = self.mock.poll_events()
        self.assertEqual(1, len(events))

    # ── token-only-hash evidence (A2/A10) ────────────────────────────

    def test_only_token_hashes_recorded_not_raw(self):
        code = self.mock.mint_pairing_code()
        status, payload = self.link(code=code)
        self.assertEqual(200, status)
        raw_token = payload["token"]
        # Exercise authenticated routes so events/results are recorded.
        http_json("POST", self.base + "/v1/servers/poll",
                  body={"info": VALID_INFO}, token=raw_token)
        http_json("POST", self.base + "/v1/servers/request-sync", body={}, token=raw_token)

        token_hash = _sha256(raw_token)
        code_hash = _sha256(code)

        # The mock records the SHA-256 of the token...
        self.assertIn(token_hash, self.mock.token_hashes())
        # ...and of revoked tokens, never the raw values.
        evidence_blobs = [
            json.dumps(self.mock.poll_events()),
            json.dumps(self.mock.request_events()),
            json.dumps(self.mock.results()),
            json.dumps(self.mock.revoked()),
            json.dumps(self.mock.token_hashes()),
        ]
        for blob in evidence_blobs:
            self.assertNotIn(raw_token, blob, "raw token leaked into evidence")
            self.assertNotIn(code, blob, "raw pairing code leaked into evidence")
        # Sanity: hashes are 64-char lowercase hex, not the raw secrets.
        self.assertEqual(64, len(token_hash))
        self.assertNotEqual(raw_token, token_hash)
        self.assertNotEqual(code, code_hash)


class LiveVerifyDriverTest(unittest.TestCase):
    """Hermetic driver-utility tests (Task 9 TDD step 2: row ordering, artifact
    selection, redaction, and evidence parsing).

    Co-located in this file because the authorized Task 9 file scope permits exactly
    one test module (scripts/test_live_mock_backend.py); these test the pure,
    network-free helpers of scripts/live_verify.py. No server or network is used.
    """

    @classmethod
    def setUpClass(cls):
        global live_verify
        import live_verify  # noqa: F401
        cls.lv = live_verify

    def test_row_order_and_task_mapping(self):
        lv = self.lv
        self.assertEqual(["1.21", "1.21.4", "1.21.11", "26.3"], lv.ROW_ORDER)
        self.assertEqual("live1_21", lv.row_task("1.21"))
        self.assertEqual("live1_21_4", lv.row_task("1.21.4"))
        self.assertEqual("live1_21_11", lv.row_task("1.21.11"))
        self.assertEqual("live26_3", lv.row_task("26.3"))
        # Oldest row is executed first and is the only Task 9 execution row.
        self.assertEqual("1.21", lv.ROW_ORDER[0])
        self.assertEqual({"1.21", "1.21.4", "1.21.11", "26.3"}, lv.TASK9_EXECUTE_ROWS)

    def test_strip_ansi(self):
        lv = self.lv
        self.assertEqual("Red plain", lv.strip_ansi("\x1b[31mRed\x1b[0m plain"))
        self.assertEqual("Cannot reload while a sync or link operation is active.",
                         lv.strip_ansi("\x1b[31mCannot reload while a sync or link "
                                       "operation is active.\x1b[0m"))

    def test_redact_and_canary_leaks(self):
        lv = self.lv
        canaries = {"token": "raw-token-abc", "code": "raw-code-xyz"}
        text = "ok\nleak raw-token-abc and raw-code-xyz\n"
        self.assertEqual(sorted([(0, "token"), (0, "code")]),
                         sorted(lv.find_canary_leaks([text], canaries)))
        redacted = lv.redact(text, canaries)
        self.assertNotIn("raw-token-abc", redacted)
        self.assertNotIn("raw-code-xyz", redacted)
        self.assertIn("[REDACTED]", redacted)
        # No leak when canaries are absent.
        self.assertEqual([], lv.find_canary_leaks(["clean"], canaries))

    def test_sha256_and_preflight_port(self):
        lv = self.lv
        self.assertEqual(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            lv.sha256_bytes(b"abc"))
        port = lv.preflight_port()
        self.assertTrue(0 < port < 65536)

    def test_set_script_loader_thread_size(self):
        lv = self.lv
        config = "# c\nscript loader thread size: 0\nother: true\n"
        self.assertIn("script loader thread size: 1",
                      lv.set_script_loader_thread_size(config, 1))
        self.assertIn("script loader thread size: 0",
                      lv.set_script_loader_thread_size(config, 0))
        # Missing key is BLOCKED (A5).
        with self.assertRaises(lv.BlockedError):
            lv.set_script_loader_thread_size("no key\n", 1)
        # Ambiguous key is BLOCKED (A5).
        with self.assertRaises(lv.BlockedError):
            lv.set_script_loader_thread_size(
                "script loader thread size: 0\nscript loader thread size: 1\n", 1)

    def test_select_paper_build(self):
        lv = self.lv
        builds = [
            {"id": 129, "channel": "STABLE",
             "downloads": {"server:default": {"name": "paper-1.21-129.jar"}}},
            {"id": 130, "channel": "STABLE",
             "downloads": {"server:default": {"name": "paper-1.21-130.jar",
                                              "size": 49049109,
                                              "checksums": {"sha256": "abc"}}}},
        ]
        selected = lv.select_paper_build(builds, "1.21", 130)
        self.assertEqual("paper-1.21-130.jar", selected["name"])
        # Missing build is BLOCKED.
        with self.assertRaises(lv.BlockedError):
            lv.select_paper_build(builds, "1.21", 999)
        # Non-STABLE build is BLOCKED.
        with self.assertRaises(lv.BlockedError):
            lv.select_paper_build(
                [{"id": 130, "channel": "EXPERIMENTAL", "downloads": {}}], "1.21", 130)
        # Missing server:default download is BLOCKED.
        with self.assertRaises(lv.BlockedError):
            lv.select_paper_build(
                [{"id": 130, "channel": "STABLE", "downloads": {}}], "1.21", 130)

    def test_select_skript_asset(self):
        lv = self.lv
        release = {"assets": [{"name": "Skript-2.9.0.jar", "size": 3340673},
                              {"name": "skript-aliases-2.9.0.zip", "size": 43916}]}
        asset = lv.select_skript_asset(release, "2.9.0", "Skript-2.9.0.jar")
        self.assertEqual(3340673, asset["size"])
        with self.assertRaises(lv.BlockedError):
            lv.select_skript_asset(release, "2.9.0", "Skript-9.9.9.jar")

    def test_cross_check_descriptor(self):
        lv = self.lv
        good = {
            "task": "live1_21",
            "java": {"languageVersion": 21},
            "paper": dict(lv.ROWS["1.21"]["paper"]),
            "skript": dict(lv.ROWS["1.21"]["skript"]),
        }
        lv.cross_check_descriptor("1.21", good)  # must not raise
        drifted = dict(good)
        drifted["paper"] = dict(good["paper"])
        drifted["paper"]["build"] = 131
        with self.assertRaises(lv.BlockedError):
            lv.cross_check_descriptor("1.21", drifted)


class LiveLaunchTest(unittest.TestCase):
    """Focused B2 launch command-construction / staging / manifest tests.

    Hermetic (synthetic jars, temp dirs); no network and no server. Written before
    the B2 launch implementation so they fail (behavioral RED) until it exists.
    """

    @classmethod
    def setUpClass(cls):
        import live_verify
        cls.lv = live_verify

    def _make_jar(self, path, manifest_text=None):
        import zipfile
        with zipfile.ZipFile(path, "w") as jar:
            jar.writestr("dummy.txt", "x")
            if manifest_text is not None:
                jar.writestr("META-INF/MANIFEST.MF", manifest_text)

    # ── manifest main-class inspection ───────────────────────────────

    def test_manifest_main_class_present(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            jar = os.path.join(tmp, "paper.jar")
            self._make_jar(jar, "Manifest-Version: 1.0\r\nMain-Class: io.papermc.paperclip.Main\r\n\r\n")
            self.assertEqual("io.papermc.paperclip.Main", lv.read_manifest_main_class(jar))

    def test_manifest_missing_blocks(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            jar = os.path.join(tmp, "paper.jar")
            self._make_jar(jar, None)  # no manifest
            with self.assertRaises(lv.BlockedError):
                lv.read_manifest_main_class(jar)

    def test_manifest_without_main_class_blocks(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            jar = os.path.join(tmp, "paper.jar")
            self._make_jar(jar, "Manifest-Version: 1.0\r\n\r\n")
            with self.assertRaises(lv.BlockedError):
                lv.read_manifest_main_class(jar)

    # ── launch command construction (B2 exact shape) ─────────────────

    def test_build_launch_command_shape(self):
        lv = self.lv
        cmd, info = lv.build_launch_command(
            "/usr/bin/java", "/tmp/paper-1.21-130.jar", 25575,
            "io.papermc.paperclip.Main")
        # Exact minimum JVM flags (B2).
        for flag in ("-Dfile.encoding=UTF-8", "-Dcom.mojang.eula.agree=true",
                     "-Ddisable.watchdog=false",
                     "-Dnet.kyori.adventure.text.warnWhenLegacyFormattingDetected=true"):
            self.assertIn(flag, cmd, "missing required flag %s" % flag)
        # -jar form when the manifest main class is present.
        self.assertIn("-jar", cmd)
        self.assertIn("/tmp/paper-1.21-130.jar", cmd)
        # Exact program args.
        self.assertIn("--nogui", cmd)
        self.assertIn("--online-mode", cmd)
        self.assertIn("false", cmd)
        self.assertIn("--port", cmd)
        self.assertIn("25575", cmd)
        self.assertEqual("io.papermc.paperclip.Main", info["main_class"])
        self.assertEqual("jar", info["form"])
        # Forbidden: nonlegacy -add-plugin, run-task properties, RCON.
        joined = " ".join(cmd)
        self.assertNotIn("-add-plugin", joined)
        self.assertNotIn("xyz.jpenilla.run-task", joined)
        self.assertNotIn("rcon", joined.lower())
        self.assertNotIn("enable-rcon=true", joined)

    def test_build_launch_command_requires_verified_main_class(self):
        lv = self.lv
        with self.assertRaises(lv.BlockedError):
            lv.build_launch_command("/usr/bin/java", "/tmp/paper.jar", 25575, None)

    def test_build_launch_command_classpath_form(self):
        lv = self.lv
        cmd, info = lv.build_launch_command(
            "/usr/bin/java", "/tmp/paper.jar", 25575, "com.example.Main",
            use_jar=False)
        self.assertIn("-cp", cmd)
        self.assertIn("com.example.Main", cmd)
        self.assertNotIn("-jar", cmd)
        self.assertEqual("cp", info["form"])

    # ── plugin staging into a fresh plugins/ dir with hash reverification ──

    def test_stage_plugin_jars_copies_and_reverifies(self):
        import tempfile, os, hashlib
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            src_dir = os.path.join(tmp, "src")
            os.makedirs(src_dir)
            plugin = os.path.join(src_dir, "EvosLabs.jar")
            skript = os.path.join(src_dir, "Skript-2.9.0.jar")
            with open(plugin, "wb") as h:
                h.write(b"plugin-bytes")
            with open(skript, "wb") as h:
                h.write(b"skript-bytes")
            run_dir = os.path.join(tmp, "run")
            os.makedirs(run_dir)
            staged = lv.stage_plugin_jars(run_dir, plugin, skript)
            plugins_dir = os.path.join(run_dir, "plugins")
            self.assertTrue(os.path.exists(os.path.join(plugins_dir, "EvosLabs.jar")))
            self.assertTrue(os.path.exists(os.path.join(plugins_dir, "Skript-2.9.0.jar")))
            # Recorded copied hashes equal the source hashes.
            self.assertEqual(hashlib.sha256(b"plugin-bytes").hexdigest(),
                             staged["plugin_sha256"])
            self.assertEqual(hashlib.sha256(b"skript-bytes").hexdigest(),
                             staged["skript_sha256"])

    def test_stage_plugin_jars_detects_tampered_copy(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            src = os.path.join(tmp, "EvosLabs.jar")
            with open(src, "wb") as h:
                h.write(b"original")
            run_dir = os.path.join(tmp, "run")
            os.makedirs(os.path.join(run_dir, "plugins"))
            # Pre-place a tampered copy; staging must detect the mismatch.
            with open(os.path.join(run_dir, "plugins", "EvosLabs.jar"), "wb") as h:
                h.write(b"tampered")
            with self.assertRaises(lv.BlockedError):
                lv.stage_plugin_jars(run_dir, src, src)


class B3CorrectionsTest(unittest.TestCase):
    """B3 fix-round-1 harness-correction tests (written before the corrections).

    Deterministic/hermetic: pure functions and fakes only, no network or server.
    These fail (behavioral RED) until the B3 corrections are implemented.
    """

    @classmethod
    def setUpClass(cls):
        import live_verify
        cls.lv = live_verify

    # ── overall status precedence: FAIL > BLOCKED > PASS ─────────────

    def test_overall_status_precedence(self):
        lv = self.lv
        def cs(*states):
            return [{"status": s} for s in states]
        self.assertEqual("PASS", lv.overall_status(cs("PASS", "PASS")))
        self.assertEqual("BLOCKED", lv.overall_status(cs("PASS", "BLOCKED")))
        self.assertEqual("FAIL", lv.overall_status(cs("PASS", "BLOCKED", "FAIL")))
        self.assertEqual("FAIL", lv.overall_status(cs("FAIL", "BLOCKED")))
        self.assertEqual("PASS", lv.overall_status(cs()))  # no checks -> PASS

    # ── broken gate: search BOTH errors and warnings for exact path/line ──

    def _res(self, errors=None, warnings=None, ok=True):
        return {"ok": ok, "errors": errors or [], "warnings": warnings or [],
                "scripts": []}

    def test_broken_exact_line_in_errors_passes(self):
        lv = self.lv
        res = self._res(errors=[{"path": "broken.sk", "line": 6, "severity": "error"}])
        state, _ = lv.find_broken_diagnostic(res, "broken.sk", 6)
        self.assertEqual("PASS", state)

    def test_broken_exact_line_in_warnings_passes(self):
        lv = self.lv
        # Skript logs the parse error at INFO => routed to warnings; must still count.
        res = self._res(errors=[], warnings=[{"path": "broken.sk", "line": 6,
                                              "severity": "warning"}])
        state, _ = lv.find_broken_diagnostic(res, "broken.sk", 6)
        self.assertEqual("PASS", state)

    def test_broken_wrong_line_fails(self):
        lv = self.lv
        res = self._res(warnings=[{"path": "broken.sk", "line": 5, "severity": "warning"}])
        state, _ = lv.find_broken_diagnostic(res, "broken.sk", 6)
        self.assertEqual("FAIL", state)

    def test_broken_absent_from_both_blocked(self):
        lv = self.lv
        res = self._res(errors=[], warnings=[])
        state, _ = lv.find_broken_diagnostic(res, "broken.sk", 6)
        self.assertEqual("BLOCKED", state)

    def test_broken_no_result_blocked(self):
        lv = self.lv
        state, _ = lv.find_broken_diagnostic(None, "broken.sk", 6)
        self.assertEqual("BLOCKED", state)

    def test_broken_wrong_path_blocked(self):
        lv = self.lv
        res = self._res(warnings=[{"path": "other.sk", "line": 6, "severity": "warning"}])
        state, _ = lv.find_broken_diagnostic(res, "broken.sk", 6)
        self.assertEqual("BLOCKED", state)

    # ── freshness enforcement ────────────────────────────────────────

    def test_require_fresh_dir_accepts_nonexistent(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "newdir")
            lv.require_fresh_dir(path, "run directory")  # must not raise
            self.assertTrue(os.path.isdir(path))

    def test_require_fresh_dir_rejects_preexisting(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "existing")
            os.makedirs(path)
            with self.assertRaises(lv.BlockedError):
                lv.require_fresh_dir(path, "run directory")

    def test_stage_plugin_jars_rejects_preexisting_jar_when_fresh(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            src = os.path.join(tmp, "EvosLabs.jar")
            with open(src, "wb") as h:
                h.write(b"bytes")
            run_dir = os.path.join(tmp, "run")
            os.makedirs(os.path.join(run_dir, "plugins"))
            # pre-existing jar in plugins/ must be rejected when freshness required
            with open(os.path.join(run_dir, "plugins", "EvosLabs.jar"), "wb") as h:
                h.write(b"bytes")  # even a MATCHING pre-existing jar is rejected
            with self.assertRaises(lv.BlockedError):
                lv.stage_plugin_jars(run_dir, src, src, require_fresh=True)

    # ── all-surface canary scan ──────────────────────────────────────

    def test_scan_all_canaries_covers_every_surface(self):
        lv = self.lv
        canaries = {"code": "raw-code-1", "token": "raw-token-1"}
        surfaces = {
            "core_console": "clean",
            "long_console": "leak raw-token-1 here",   # leak in LONG console
            "mock_results": "clean",
            "result_json": "clean",
            "summary": "clean",
            "docs": "clean",
        }
        leaks = lv.scan_all_canaries(surfaces, canaries)
        self.assertEqual([("long_console", "token")], leaks)

    def test_scan_all_canaries_clean(self):
        lv = self.lv
        canaries = {"code": "raw-code-1", "token": "raw-token-1"}
        surfaces = {"core_console": "clean", "long_console": "clean"}
        self.assertEqual([], lv.scan_all_canaries(surfaces, canaries))

    # ── long-job timing helpers (deterministic, fakes) ──────────────

    def test_long_timing_pending_and_no_early_result(self):
        lv = self.lv
        # fake clock + fake result count
        now = [0.0]
        results = []
        clock = lambda: now[0]
        # handle pending, no result yet
        pending, early = lv.long_pending_state(clock, start=0.0, results=results,
                                              result_count=len(results))
        self.assertTrue(pending)
        self.assertFalse(early)
        # a result arrives -> no longer pending, and it was "early" if before completion
        results.append({"ok": True})
        pending, early = lv.long_pending_state(clock, start=0.0, results=results,
                                              result_count=len(results),
                                              completed_at=10.0)
        self.assertFalse(pending)

    def test_long_timing_quiescence_window(self):
        lv = self.lv
        # exactly-one must be asserted only after a quiescence window with no new result
        counts = [1, 1, 1]  # stable count across the window
        self.assertTrue(lv.quiescence_observed(counts, window=3))
        counts2 = [1, 2, 2]  # a late duplicate arrived during the window
        self.assertFalse(lv.quiescence_observed(counts2, window=3))


class B4HarnessRepairsTest(unittest.TestCase):
    """B4 fix-round-2 harness-repair tests (written before the repairs).

    Covers: job-specific mock claim/delivery events (routine polls cannot claim;
    claim poll excluded from heartbeat counts), evidence copy out of build before
    any clean, result-write failure = BLOCKED (never swallowed), and the stale
    broken.sk comment (line 5 -> 6). Deterministic/hermetic only.
    """

    @classmethod
    def setUpClass(cls):
        import live_verify
        import live_mock_backend
        cls.lv = live_verify
        cls.mock_mod = live_mock_backend

    def setUp(self):
        self.mock = self.mock_mod.LiveMockBackend()
        self.mock.start()
        self.addCleanup(self.mock.stop)
        self.base = self.mock.base_url

    # ── job-specific claim/delivery events ───────────────────────────

    def _link(self):
        code = self.mock.mint_pairing_code()
        status, payload = http_json("POST", self.base + "/v1/servers/link",
                                    body={"code": code, "info": VALID_INFO})
        self.assertEqual(200, status)
        return payload["token"]

    def _poll(self, token):
        return http_json("POST", self.base + "/v1/servers/poll",
                         body={"info": VALID_INFO}, token=token)

    def test_claim_events_record_job_id(self):
        token = self._link()
        self.mock.queue_job_on_request_sync("job-42")
        self._poll(token)  # delivers job-42
        claims = self.mock.claim_events()
        self.assertEqual(1, len(claims))
        self.assertEqual("job-42", claims[0]["jobId"])

    def test_routine_poll_does_not_claim(self):
        token = self._link()
        self._poll(token)  # no job queued -> routine heartbeat
        self._poll(token)
        self.assertEqual([], self.mock.claim_events())

    def test_poll_event_records_jobId_field(self):
        token = self._link()
        self.mock.queue_job_on_request_sync("job-7")
        self._poll(token)   # claim poll
        self._poll(token)   # routine heartbeat
        events = self.mock.poll_events()
        self.assertEqual("job-7", events[0].get("jobId"))
        self.assertIsNone(events[1].get("jobId"))

    def test_claim_wait_filtered_by_job_id(self):
        lv = self.lv
        token = self._link()
        self.mock.queue_job_on_request_sync("job-a")
        self.mock.queue_job_on_request_sync("job-b")
        self._poll(token)  # delivers job-a
        # job-b not yet delivered -> not claimed
        self.assertFalse(lv.job_claimed(self.mock.claim_events(), "job-b"))
        self.assertTrue(lv.job_claimed(self.mock.claim_events(), "job-a"))
        self._poll(token)  # delivers job-b
        self.assertTrue(lv.job_claimed(self.mock.claim_events(), "job-b"))

    def test_heartbeat_count_excludes_claim_polls(self):
        lv = self.lv
        token = self._link()
        self.mock.queue_job_on_request_sync("job-h")
        self._poll(token)  # claim poll (delivers job-h) - NOT a heartbeat
        self._poll(token)  # routine heartbeat
        self._poll(token)  # routine heartbeat
        events = self.mock.poll_events()
        self.assertEqual(2, lv.routine_heartbeat_count(events))
        self.assertEqual(3, len(events))

    # ── evidence copy out of build before any clean ──────────────────

    def test_copy_run_evidence_copies_result_and_logs(self):
        import tempfile, os, json
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = os.path.join(tmp, "buildrun")
            core_dir = os.path.join(run_dir, "core")
            os.makedirs(os.path.join(core_dir, "logs"))
            baseline = {
                "server.properties": "server-ip=127.0.0.1\n",
                "plugins/EvosLabs/config.yml": "api:\n  url: http://127.0.0.1\n",
                "plugins/Skript/config.sk": "script loader thread size: 1\n",
                "plugins/Skript/scripts/unmanaged.sk": "# unmanaged\n",
                "plugins/Skript/scripts/evoslabs/valid-v1.sk": "# managed\n",
            }
            for relative, text in baseline.items():
                path = os.path.join(core_dir, *relative.split("/"))
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w") as handle:
                    handle.write(text)
            with open(os.path.join(run_dir, "result.json"), "w") as h:
                h.write(json.dumps({"status": "PASS"}))
            log_path = os.path.join(core_dir, "logs", "latest.log")
            with open(log_path, "w") as h:
                h.write("log-line clean\n")
            dest_root = os.path.join(tmp, "evidence", "runs")
            snapshot = lambda: {rel: lv.sha256_bytes(data) for rel, data in
                                lv._tree_bytes(run_dir, {}).items()}
            before = snapshot()
            dest = lv.copy_run_evidence(run_dir, "run-123", dest_root, canaries={})
            self.assertTrue(os.path.isfile(os.path.join(dest, "result.json")))
            log_dst = os.path.join(dest, "core", "logs", "latest.log")
            self.assertTrue(os.path.isfile(log_dst))
            self.assertIn("run-123", dest)
            with open(log_dst) as h:
                self.assertEqual("log-line clean\n", h.read())
            self.assertEqual(before, snapshot(),
                             "clean atomic copy modified forensic source")

            # Raw source is a sticky FAIL, never a sanitized authoritative PASS.
            with open(log_path, "a") as h:
                h.write("raw-secret-abc123\n")
            before_raw = snapshot()
            with self.assertRaises(lv.FailError):
                lv.copy_run_evidence(run_dir, "run-raw", dest_root,
                                     canaries={"code": "raw-secret-abc123"})
            self.assertEqual(before_raw, snapshot(),
                             "raw forensic source was modified")
            self.assertFalse(os.path.exists(os.path.join(dest_root, "run-raw")))

    # ── result-write failure = BLOCKED, never swallowed ──────────────

    def test_write_result_json_failure_raises_blocked(self):
        lv = self.lv
        # A path whose parent is a file (not a dir) forces a write failure.
        import tempfile, os
        with tempfile.TemporaryDirectory() as tmp:
            blocker = os.path.join(tmp, "afile")
            with open(blocker, "w") as h:
                h.write("x")
            bad_path = os.path.join(blocker, "result.json")  # parent is a file
            with self.assertRaises(lv.BlockedError):
                lv.write_result_json(bad_path, "{}")

    def test_write_result_json_success(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "sub", "result.json")
            lv.write_result_json(path, "{}")
            self.assertTrue(os.path.isfile(path))

    # ── broken.sk comment corrected to line 6 ────────────────────────

    def test_broken_sk_comment_references_line_6(self):
        lv = self.lv
        text = lv._read_fixture("broken.sk")
        self.assertIn("line 6", text.lower())
        self.assertNotIn("line 5 is intentionally invalid", text.lower())


class B4LongTimingTest(unittest.TestCase):
    """B4 harness repairs #2/#3: independent Skript-marker long timing and the
    non-circular early-result logic (reviewer CRITICAL defect). Test-first."""

    @classmethod
    def setUpClass(cls):
        import live_verify
        cls.lv = live_verify

    # ── non-circular early-result logic ──────────────────────────────

    def test_no_result_not_early(self):
        self.assertFalse(self.lv.is_early_result(0, False))
        self.assertFalse(self.lv.is_early_result(0, True))

    def test_result_before_independent_completion_is_early(self):
        # A result exists but the independent completion marker has NOT been reached.
        self.assertTrue(self.lv.is_early_result(1, False))

    def test_result_after_independent_completion_not_early(self):
        # Completion marker reached first; a result after it is NOT early.
        self.assertFalse(self.lv.is_early_result(1, True))

    def test_completion_never_derived_from_result(self):
        # The circular defect: completion must come from the independent marker, so a
        # result alone (no marker) is early, never "completed".
        self.assertTrue(self.lv.is_early_result(2, False))

    # ── independent console-marker detection + duration ─────────────

    def test_console_marker_time_parses_timestamp(self):
        text = ("[10:16:36] [Server thread/INFO]: [Skript] loading trigger 'on load'\n"
                "[10:16:39] [Thread-5/INFO]: [Skript] loaded 1 structure from x.sk\n")
        self.assertEqual(10*3600+16*60+36,
                         self.lv.console_marker_time(text, "loading trigger"))
        self.assertEqual(10*3600+16*60+39,
                         self.lv.console_marker_time(text, "loaded 1 structure"))

    def test_console_marker_time_missing_returns_none(self):
        self.assertIsNone(self.lv.console_marker_time("[10:00:00] [X/INFO]: hi", "nope"))
        self.assertIsNone(self.lv.console_marker_time("", "loading trigger"))

    def test_marker_duration(self):
        self.assertEqual(3, self.lv.marker_duration(100, 103))
        self.assertIsNone(self.lv.marker_duration(None, 103))
        self.assertIsNone(self.lv.marker_duration(100, None))

    def test_independent_completion_reached(self):
        self.assertTrue(self.lv.independent_completion_reached(
            "... evoslabs-long-load-end ...", "evoslabs-long-load-end"))
        self.assertFalse(self.lv.independent_completion_reached(
            "... still loading ...", "evoslabs-long-load-end"))

    # ── verbosity: very high applied to the long server only ────────

    def test_set_skript_verbosity_very_high(self):
        import tempfile, os
        lv = self.lv
        with tempfile.TemporaryDirectory() as tmp:
            cfg = os.path.join(tmp, "config.sk")
            with open(cfg, "w") as h:
                h.write("skript:\n    verbosity: normal\n    other: keep\n")
            lv.set_skript_verbosity(cfg, "very high")
            with open(cfg) as h:
                text = h.read()
            self.assertIn("verbosity: very high", text)
            self.assertIn("other: keep", text)  # other keys preserved


if __name__ == "__main__":
    unittest.main()
