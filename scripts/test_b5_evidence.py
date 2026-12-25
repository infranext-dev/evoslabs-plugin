#!/usr/bin/env python3
"""B5 section-1 evidence-containment tests (behavioral RED first).

copy_run_evidence() must be narrowed to an explicit ALLOWLIST of required redacted
material and MUST EXCLUDE credentials/worlds/caches/libraries/versions/binaries.
These tests compile against the current B4 copy_run_evidence and fail behaviorally
because B4 copies everything under the run dir (including server-token, worlds, jars).
"""
import builtins
import contextlib
import hashlib
import io
import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__)))
import live_verify as lv  # noqa: E402


def make_complete_run(tmp, layout="root", with_result=True, run_dir_name="run"):
    """Create a hermetic staged run with baseline evidence and excluded material."""
    run_dir = os.path.join(tmp, run_dir_name)
    server_dir = run_dir if layout == "root" else os.path.join(run_dir, layout)
    os.makedirs(os.path.join(server_dir, "logs"))
    os.makedirs(os.path.join(server_dir, "plugins", "EvosLabs"))
    os.makedirs(os.path.join(server_dir, "plugins", "Skript", "scripts", "evoslabs"))
    os.makedirs(os.path.join(run_dir, "world"))
    os.makedirs(os.path.join(run_dir, "libraries"))

    def write(relative, text, binary=False):
        path = os.path.join(server_dir, *relative.split("/"))
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb" if binary else "w") as handle:
            handle.write(text)

    if with_result:
        with open(os.path.join(run_dir, "result.json"), "w") as handle:
            json.dump({
                "status": "PASS",
                "plugin_sha256": "c" * 64,
                "artifacts": {
                    "paper": {"sha256": "a" * 64},
                    "skript": {"sha256": "b" * 64},
                },
            }, handle)
    write("logs/latest.log", "[10:00:00] [Server thread/INFO]: hello\n")
    write("server.properties", "server-ip=127.0.0.1\nonline-mode=false\n")
    write("plugins/EvosLabs/config.yml", "api:\n  url: http://127.0.0.1\n")
    write("plugins/Skript/config.sk", "script loader thread size: 1\n")
    write("plugins/Skript/scripts/unmanaged.sk", "# unmanaged fixture\n")
    write("plugins/Skript/scripts/evoslabs/valid-v1.sk", "# managed remote fixture\n")

    # Excluded material (credentials / worlds / caches / binaries).
    write("plugins/EvosLabs/server-token", "RAW-TOKEN-SECRET")
    with open(os.path.join(run_dir, "world", "level.dat"), "wb") as handle:
        handle.write(b"WORLDDATA")
    with open(os.path.join(run_dir, "libraries", "lib.jar"), "wb") as handle:
        handle.write(b"JARBYTES")
    write("plugins/EvosLabs-0.1.0-SNAPSHOT.jar", b"PLUGINJAR", binary=True)
    return run_dir


def stage_baseline_after_freshness(core_dir, loader_thread_size=1):
    """Stage required evidence only after the real driver created the run root."""
    os.makedirs(os.path.join(core_dir, "logs"), exist_ok=True)
    plugin_dir = os.path.join(core_dir, "plugins", "EvosLabs")
    scripts_dir = os.path.join(core_dir, "plugins", "Skript", "scripts")
    managed = os.path.join(scripts_dir, "evoslabs")
    os.makedirs(plugin_dir, exist_ok=True)
    os.makedirs(managed, exist_ok=True)
    files = {
        "logs/latest.log": "[10:00:00] [Server thread/INFO]: hello\n",
        "server.properties": "server-ip=127.0.0.1\nonline-mode=false\n",
        "plugins/EvosLabs/config.yml": "api:\n  url: http://127.0.0.1\n",
        "plugins/Skript/config.sk":
            "script loader thread size: %d\n" % loader_thread_size,
        "plugins/Skript/scripts/unmanaged.sk": "# unmanaged fixture\n",
        "plugins/Skript/scripts/evoslabs/valid-v1.sk": "# managed remote fixture\n",
    }
    for relative, text in files.items():
        path = os.path.join(core_dir, *relative.split("/"))
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
    return {"plugin_dir": plugin_dir, "scripts_dir": scripts_dir,
            "managed_root": managed}


def raw_labels(text, raw_by_label):
    """Return labels only; never include a raw canary in an assertion message."""
    if isinstance(text, bytes):
        return sorted(label for label, raw in raw_by_label.items()
                      if raw and raw.encode("utf-8") in text)
    return sorted(label for label, raw in raw_by_label.items()
                  if raw and raw in text)


def assert_no_raw(test, text, raw_by_label, surface):
    leaks = raw_labels(text, raw_by_label)
    test.assertFalse(leaks, "raw canary labels in %s: %s" % (surface, leaks))


def assert_tree_no_raw(test, root, raw_by_label):
    """Inspect every retained file, including extension-less files and manifest."""
    for current, dirs, files in os.walk(root):
        dirs.sort()
        for name in sorted(files):
            path = os.path.join(current, name)
            rel = os.path.relpath(path, root)
            assert_no_raw(test, rel, raw_by_label, "retained path")
            with open(path, "rb") as handle:
                assert_no_raw(test, handle.read(), raw_by_label, rel)


class B5EvidenceAllowlistTest(unittest.TestCase):
    def _make_run_dir(self, tmp):
        return make_complete_run(tmp)

    def test_excludes_credentials_worlds_caches_binaries(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = self._make_run_dir(tmp)
            dest = lv.copy_run_evidence(run_dir, "run1", os.path.join(tmp, "out"),
                                        canaries={"token": "RAW-TOKEN-SECRET"})
            # Allowed material IS copied.
            self.assertTrue(os.path.isfile(os.path.join(dest, "result.json")))
            self.assertTrue(os.path.isfile(os.path.join(dest, "logs", "latest.log")))
            # Excluded material must NOT be copied (B4 copies them -> RED).
            self.assertFalse(os.path.exists(
                os.path.join(dest, "plugins", "EvosLabs", "server-token")),
                "server-token credential must be excluded")
            self.assertFalse(os.path.exists(os.path.join(dest, "world")),
                             "world/ must be excluded")
            self.assertFalse(os.path.exists(os.path.join(dest, "libraries")),
                             "libraries/ must be excluded")
            self.assertFalse(os.path.exists(
                os.path.join(dest, "plugins", "EvosLabs-0.1.0-SNAPSHOT.jar")),
                "plugin jar binary must be excluded")

    def test_no_raw_canary_in_any_copied_text(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = self._make_run_dir(tmp)
            with open(os.path.join(run_dir, "logs", "latest.log"), "a") as h:
                h.write("token=RAW-TOKEN-SECRET\n")
            before = source_snapshot(run_dir)
            dest = os.path.join(tmp, "out", "run2")
            with self.assertRaises(lv.FailError):
                lv.copy_run_evidence(run_dir, "run2", os.path.join(tmp, "out"),
                                     canaries={"token": "RAW-TOKEN-SECRET"})
            self.assertTrue(before == source_snapshot(run_dir),
                            "raw forensic source was modified")
            self.assertFalse(os.path.exists(dest),
                             "raw source was sanitized into an authoritative PASS copy")


class PreliveEvidenceAllowlistTest(unittest.TestCase):
    def test_fixtures_and_server_properties_allowed_in_every_layout(self):
        for layout in ("root", "core", "long"):
            with self.subTest(layout=layout), tempfile.TemporaryDirectory() as tmp:
                run_dir = make_complete_run(tmp, layout=layout)
                with open(os.path.join(run_dir, "result.json")) as handle:
                    original_result = json.load(handle)
                dest = lv.copy_run_evidence(run_dir, "layout-" + layout,
                                            os.path.join(tmp, "out"), canaries={})
                prefix = "" if layout == "root" else layout + "/"
                required = (
                    "server.properties",
                    "plugins/EvosLabs/config.yml",
                    "plugins/Skript/config.sk",
                    "plugins/Skript/scripts/unmanaged.sk",
                    "plugins/Skript/scripts/evoslabs/valid-v1.sk",
                    "logs/latest.log",
                )
                for relative in required:
                    self.assertTrue(os.path.isfile(os.path.join(dest, prefix + relative)),
                                    "required redacted evidence was not copied: " + prefix + relative)
                with open(os.path.join(dest, "result.json")) as handle:
                    copied_result = json.load(handle)
                self.assertEqual(original_result["artifacts"], copied_result["artifacts"])
                self.assertEqual(original_result["plugin_sha256"],
                                 copied_result["plugin_sha256"])

    def test_missing_run_directory_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = os.path.join(tmp, "missing")
            dest = os.path.join(tmp, "out", "missing-run")
            with self.assertRaises(lv.BlockedError):
                lv.copy_run_evidence(missing, "missing-run", os.path.join(tmp, "out"))
            self.assertFalse(os.path.exists(dest), "missing run created an empty PASS evidence dir")

    def test_missing_root_result_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = make_complete_run(tmp, with_result=False)
            with self.assertRaises(lv.BlockedError):
                lv.copy_run_evidence(run_dir, "no-result", os.path.join(tmp, "out"))

    def test_missing_required_baseline_evidence_is_blocked(self):
        cases = (
            ("core", "server.properties"),
            ("core", "plugins/EvosLabs/config.yml"),
            ("core", "plugins/Skript/config.sk"),
            ("core", "plugins/Skript/scripts/unmanaged.sk"),
            ("core", "plugins/Skript/scripts/evoslabs"),
            ("core", "logs/latest.log"),
            ("long", "logs/latest.log"),
            ("long", "server.properties"),
        )
        for layout, suffix in cases:
            with self.subTest(layout=layout, suffix=suffix), tempfile.TemporaryDirectory() as tmp:
                run_dir = make_complete_run(tmp, layout=layout)
                target = os.path.join(run_dir, layout, *suffix.split("/"))
                if os.path.isdir(target):
                    shutil.rmtree(target)
                else:
                    os.remove(target)
                with self.assertRaises(lv.BlockedError):
                    lv.copy_run_evidence(run_dir, "missing-baseline",
                                         os.path.join(tmp, "out"))

    def test_scenario_specific_fixture_is_not_required_after_early_failure(self):
        # Passing characterization: broken.sk/long.sk are not baseline evidence and
        # must not be invented as requirements when the pipeline failed before staging.
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = make_complete_run(tmp, layout="core")
            with open(os.path.join(run_dir, "result.json"), "w") as handle:
                json.dump({"status": "BLOCKED", "checks": [
                    {"name": "pipeline", "status": "BLOCKED", "detail": "early failure"}
                ]}, handle)
            dest = lv.copy_run_evidence(run_dir, "early", os.path.join(tmp, "out"))
            self.assertTrue(os.path.isfile(os.path.join(dest, "result.json")))
            self.assertFalse(os.path.exists(os.path.join(
                dest, "core", "plugins", "Skript", "scripts", "evoslabs", "broken.sk")))
            self.assertFalse(os.path.exists(os.path.join(
                dest, "long", "plugins", "Skript", "scripts", "evoslabs", "long.sk")))

    def test_binary_content_in_allowlisted_fixture_is_blocked(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = make_complete_run(tmp)
            fixture = os.path.join(run_dir, "plugins", "Skript", "scripts", "unmanaged.sk")
            with open(fixture, "wb") as handle:
                handle.write(b"\x00\xff\xfe\x01")
            dest = os.path.join(tmp, "out", "binary-content")
            with self.assertRaises(lv.BlockedError):
                lv.copy_run_evidence(run_dir, "binary-content", os.path.join(tmp, "out"))
            self.assertFalse(os.path.exists(os.path.join(
                dest, "plugins", "Skript", "scripts", "unmanaged.sk")))

    def test_allowlisted_binary_path_never_uses_binary_copy_fallback(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = make_complete_run(tmp)
            payload = os.path.join(run_dir, "plugins", "Skript", "scripts",
                                    "evoslabs", "payload.bin")
            with open(payload, "wb") as handle:
                handle.write(b"\x00\x01\x02")
            original = lv._evidence_allowed

            def allow_payload(relative):
                return relative.endswith("payload.bin") or original(relative)

            with mock.patch.object(lv, "_evidence_allowed", side_effect=allow_payload):
                with self.assertRaises(lv.BlockedError):
                    lv.copy_run_evidence(run_dir, "binary-path", os.path.join(tmp, "out"))
            self.assertFalse(os.path.exists(os.path.join(
                tmp, "out", "binary-path", "plugins", "Skript", "scripts",
                "evoslabs", "payload.bin")))


class PreliveEvidenceFinalizationTest(unittest.TestCase):
    """Round-1/2 intents migrated to read-only source + atomic publication."""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.tmp = self.temp.name
        self.build_live = os.path.join(self.tmp, "build", "live")
        self.evidence_runs = os.path.join(self.tmp, "evidence", "runs")
        for name, value in (("BUILD_LIVE", self.build_live),
                            ("EVIDENCE_RUNS", self.evidence_runs)):
            patcher = mock.patch.object(lv, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        self.row = "1.21"
        self.run_id = "run1"
        self.run_dir = make_complete_run(
            self.tmp, run_dir_name=os.path.join("build", "live", self.row, self.run_id))
        self.dest = os.path.join(self.evidence_runs, self.run_id)
        self.result = {
            "row": self.row, "run_id": self.run_id, "run_dir": self.run_dir,
            "status": "PASS", "checks": [],
        }
        self.canaries = {"token": "RAW-FINAL-CANARY"}

        def check(name, status, detail=""):
            if isinstance(status, bool):
                status = "PASS" if status else "FAIL"
            self.result["checks"].append(
                {"name": name, "status": status, "detail": detail})
            return status

        self.check = check

    def finalize(self):
        before = source_snapshot(self.run_dir)
        try:
            return lv._finalize_evidence(self.result, self.row, self.canaries, self.check)
        finally:
            after = source_snapshot(self.run_dir)
            self.assertTrue(before == after, "forensic source bytes/links changed")

    def assert_final_persisted(self, expected_status):
        payloads = []
        names = [name for name in ("result.json", "probe-result.json")
                 if os.path.exists(os.path.join(self.dest, name))]
        self.assertTrue(names, "no authoritative destination result")
        for name in names:
            path = os.path.join(self.dest, name)
            with open(path, "rb") as handle:
                payloads.append(json.loads(handle.read().decode("utf-8")))
        manifest_path = os.path.join(self.dest, "evidence-manifest.json")
        self.assertTrue(os.path.isfile(manifest_path), "final manifest was not persisted")
        with open(manifest_path, "rb") as handle:
            manifest = json.load(handle)
        payloads.append(manifest)
        for payload in payloads:
            self.assertEqual(expected_status, payload.get("status"))
            self.assertEqual(self.dest, payload.get("evidence_copy"))
            checks = {c.get("name"): c.get("status")
                      for c in payload.get("checks", [])}
            for name in ("evidence-input", "evidence-copy", "evidence-canary-scan"):
                self.assertIn(name, checks)
        self.assertEqual(expected_status, manifest.get("overall_status"))
        for entry in manifest.get("included", []):
            path = os.path.join(self.dest, *entry["path"].split("/"))
            self.assertTrue(os.path.isfile(path), "manifest path missing: " + entry["path"])
            self.assertEqual(lv.sha256_file(path), entry["sha256"],
                             "stale manifest SHA for " + entry["path"])
        return payloads, manifest

    def test_copy_failure_persists_final_blocked_result_and_manifest(self):
        with mock.patch.object(lv, "_snapshot_source",
                               side_effect=lv.BlockedError("injected copy failure")):
            result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assertEqual(self.dest, result.get("evidence_copy"))
        self.assert_final_persisted("BLOCKED")
        checks = {c["name"]: c["status"] for c in result["checks"]}
        self.assertEqual("BLOCKED", checks.get("evidence-input"))

    def test_scan_failure_is_bounded_and_persists_blocked(self):
        with mock.patch.object(lv, "_scan_retained_evidence", create=True,
                               side_effect=OSError("injected scan failure")) as scan:
            with self.assertRaises(lv.EvidencePublicationAbort):
                self.finalize()
        self.assertLessEqual(scan.call_count, 2,
                             "initial + one terminal attempt exceeded the fault bound")
        self.assertFalse(os.path.exists(self.dest),
                         "terminal scan fault left authoritative output")

    def test_bounded_scan_errors_do_not_leave_stale_persisted_status(self):
        calls = []

        def unstable_scan(_dest, _canaries):
            calls.append(len(calls) + 1)
            return [], [("scan-%d" % len(calls), "OSError")]

        with mock.patch.object(lv, "_scan_retained_evidence", side_effect=unstable_scan):
            with self.assertRaises(lv.EvidencePublicationAbort):
                self.finalize()
        self.assertLessEqual(len(calls), 2)
        self.assertFalse(os.path.exists(self.dest))

    def test_write_failure_retries_and_persists_blocked_not_stale_pass(self):
        real_write = lv.write_result_json
        calls = []

        def fail_first(path, text):
            calls.append(path)
            if len(calls) == 1:
                raise lv.BlockedError("injected write failure")
            return real_write(path, text)

        with mock.patch.object(lv, "write_result_json", side_effect=fail_first):
            result = self.finalize()
        self.assertGreaterEqual(len(calls), 2)
        self.assertEqual("BLOCKED", result.get("status"))
        self.assert_final_persisted("BLOCKED")
        checks = {c["name"]: c["status"] for c in result["checks"]}
        self.assertEqual("BLOCKED", checks.get("evidence-publication"))

    def test_leak_persists_fail_in_result_and_manifest(self):
        real_write = lv.write_result_json
        calls = []

        def raw_once(path, text):
            calls.append(path)
            evidence = [p for p in calls if os.path.abspath(self.evidence_runs) in os.path.abspath(p)]
            if len(evidence) == 1:
                return real_write(path, text + "\nRAW-FINAL-CANARY")
            return real_write(path, text)

        with mock.patch.object(lv, "write_result_json", side_effect=raw_once):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        self.assert_final_persisted("FAIL")
        assert_tree_no_raw(self, self.dest, {"current": "RAW-FINAL-CANARY"})
        checks = {c["name"]: c["status"] for c in result["checks"]}
        self.assertEqual("FAIL", checks.get("evidence-canary-scan"))

    def test_final_scan_covers_every_retained_file_even_without_extension(self):
        real_verify = lv._verify_tree
        calls = []

        def inject_first(_dest, expected, canaries):
            calls.append(1)
            if len(calls) == 1:
                with open(os.path.join(_dest, "notes"), "w") as handle:
                    handle.write("RAW-FINAL-CANARY\n")
            return real_verify(_dest, expected, canaries)

        with mock.patch.object(lv, "_verify_tree", side_effect=inject_first):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        self.assert_final_persisted("FAIL")
        assert_tree_no_raw(self, self.dest, {"current": "RAW-FINAL-CANARY"})

    def test_round2_merged_registry_sanitizes_actual_result_and_final_artifacts(self):
        previous_raw = "RAW-PREVIOUS-SAME-LABEL-CANARY"
        current_raw = self.canaries["token"]
        raw_by_label = {"previous": previous_raw, "current": current_raw}
        self.check("raw-details", "PASS",
                   "nested previous=%s current=%s" % (previous_raw, current_raw))
        self.result["broken_result"] = {
            "errors": [{"path": "broken.sk", "line": 6, "message": previous_raw}],
            "extension-less": {"value": current_raw},
        }
        with open(os.path.join(self.run_dir, "logs", "latest.log"), "a") as handle:
            handle.write(previous_raw + "\n")
        with mock.patch.object(lv, "_CANARY_REGISTRY", [{"token": previous_raw}]):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        assert_no_raw(self, json.dumps(result, default=str), raw_by_label,
                      "actual returned result object")
        assert_tree_no_raw(self, self.dest, raw_by_label)
        self.assert_final_persisted("FAIL")

    def test_round2_retained_extensionless_leak_is_sanitized_but_sticky_fail(self):
        current_raw = self.canaries["token"]
        real_verify = lv._verify_tree
        calls = []

        def inject_first(dest, expected, canaries):
            calls.append(1)
            if len(calls) == 1:
                with open(os.path.join(dest, "notes"), "w") as handle:
                    handle.write(current_raw + "\n")
            return real_verify(dest, expected, canaries)

        with mock.patch.object(lv, "_verify_tree", side_effect=inject_first):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        assert_tree_no_raw(self, self.dest, {"current": current_raw})
        self.assert_final_persisted("FAIL")

    def test_round2_manifest_excluded_metadata_uses_merged_registry(self):
        previous_raw = "RAW-PREVIOUS-MANIFEST-CANARY"
        with open(os.path.join(self.run_dir, previous_raw), "w") as handle:
            handle.write("excluded metadata path\n")
        with mock.patch.object(lv, "_CANARY_REGISTRY", [{"token": previous_raw}]):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        assert_tree_no_raw(self, self.dest, {"previous": previous_raw})
        self.assert_final_persisted("FAIL")

    def test_round2_retained_path_canary_is_fail_and_sanitized(self):
        current_raw = self.canaries["token"]
        path = os.path.join(self.run_dir, "plugins", "Skript", "scripts",
                            "evoslabs", "notes-" + current_raw + ".sk")
        with open(path, "w") as handle:
            handle.write("# safe text\n")
        result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        assert_tree_no_raw(self, self.dest, {"current": current_raw})
        self.assert_final_persisted("FAIL")

    def test_round2_missing_root_result_final_path_is_sticky_blocked(self):
        os.remove(os.path.join(self.run_dir, "result.json"))
        result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assertEqual("missing", result.get("input_result_state"))
        self.assertFalse(os.path.exists(os.path.join(self.run_dir, "result.json")))
        self.assert_final_persisted("BLOCKED")

    def test_round2_missing_run_final_path_is_blocked(self):
        missing = os.path.join(self.tmp, "missing-run")
        self.result["run_dir"] = missing
        result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assertFalse(os.path.exists(missing))
        self.assert_final_persisted("BLOCKED")

    def test_round2_missing_baseline_and_latest_log_final_paths_are_blocked(self):
        for suffix in ("server.properties", "logs/latest.log"):
            with self.subTest(suffix=suffix):
                with tempfile.TemporaryDirectory() as other:
                    run_dir = make_complete_run(
                        other, run_dir_name=os.path.join("build", "live", "1.21", "run1"))
                    os.remove(os.path.join(run_dir, *suffix.split("/")))
                    before = source_snapshot(run_dir)
                    result = {"row": "1.21", "run_id": "run1", "run_dir": run_dir,
                              "status": "PASS", "checks": []}

                    def check(name, status, detail=""):
                        result["checks"].append(
                            {"name": name, "status": status, "detail": detail})
                        return status

                    dest = os.path.join(other, "evidence", "runs", "run1")
                    with mock.patch.object(lv, "BUILD_LIVE",
                                           os.path.join(other, "build", "live")), \
                            mock.patch.object(lv, "EVIDENCE_RUNS",
                                              os.path.join(other, "evidence", "runs")):
                        lv._finalize_evidence(result, "1.21", {}, check)
                    self.assertEqual("BLOCKED", result.get("status"))
                    self.assertTrue(before == source_snapshot(run_dir))
                    for path in (os.path.join(dest, "result.json"),
                                 os.path.join(dest, "evidence-manifest.json")):
                        self.assertTrue(os.path.isfile(path))
                        with open(path) as handle:
                            self.assertEqual("BLOCKED", json.load(handle).get("status"))

    def test_round2_source_symlink_finalizes_blocked_without_external_copy(self):
        external = os.path.join(self.tmp, "external-latest.log")
        with open(external, "w") as handle:
            handle.write("EXTERNAL-CONTENT-MUST-NOT-BE-COPIED\n")
        latest = os.path.join(self.run_dir, "logs", "latest.log")
        os.remove(latest)
        os.symlink(external, latest)
        result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assert_final_persisted("BLOCKED")
        assert_tree_no_raw(self, self.dest,
                           {"external": "EXTERNAL-CONTENT-MUST-NOT-BE-COPIED"})

    def test_round2_contradictory_dual_results_are_identical_blocked(self):
        probe = os.path.join(self.run_dir, "probe-result.json")
        with open(probe, "w") as handle:
            json.dump({"status": "FAIL", "contradictory": True}, handle)
        result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        payloads, manifest = self.assert_final_persisted("BLOCKED")
        self.assertEqual(payloads[0], payloads[1])
        expected = json.dumps(result, default=str).encode("utf-8")
        for name in ("result.json", "probe-result.json"):
            with open(os.path.join(self.dest, name), "rb") as handle:
                self.assertTrue(expected == handle.read())
        included = {e["path"]: e["sha256"] for e in manifest.get("included", [])}
        self.assertEqual(hashlib.sha256(expected).hexdigest(), included.get("result.json"))
        self.assertEqual(included.get("result.json"), included.get("probe-result.json"))

    def test_existing_probe_result_is_finalized_without_stale_dual_result(self):
        os.rename(os.path.join(self.run_dir, "result.json"),
                  os.path.join(self.run_dir, "probe-result.json"))
        result = self.finalize()
        self.assertEqual("PASS", result.get("status"))
        self.assertFalse(os.path.exists(os.path.join(self.run_dir, "result.json")))
        self.assertFalse(os.path.exists(os.path.join(self.dest, "result.json")))
        probe_path = os.path.join(self.dest, "probe-result.json")
        expected_text = json.dumps(result, default=str)
        with open(probe_path) as handle:
            self.assertEqual(expected_text, handle.read())
        self.assert_final_persisted("PASS")

    def test_manifest_hash_is_recomputed_after_final_result_write(self):
        result = self.finalize()
        expected_text = json.dumps(result, default=str)
        expected_sha = hashlib.sha256(expected_text.encode("utf-8")).hexdigest()
        with open(os.path.join(self.dest, "evidence-manifest.json")) as handle:
            manifest = json.load(handle)
        entries = {e.get("path"): e.get("sha256") for e in manifest.get("included", [])}
        self.assertEqual(expected_sha, entries.get("result.json"))
        with open(os.path.join(self.dest, "result.json")) as handle:
            self.assertEqual(expected_text, handle.read())
        self.assert_final_persisted(result["status"])


class PreliveEvidenceRound2OutputAndLinkTest(unittest.TestCase):
    def test_round2_every_source_symlink_shape_is_rejected_before_copy(self):
        for case in ("root", "latest-log", "fixture", "directory"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                run_dir = make_complete_run(tmp)
                external = os.path.join(tmp, "external-" + case)
                os.makedirs(external)
                external_file = os.path.join(external, "content.log")
                with open(external_file, "w") as handle:
                    handle.write("EXTERNAL-SYMLINK-CONTENT\n")
                source = run_dir
                if case == "root":
                    source = os.path.join(tmp, "root-link")
                    os.symlink(run_dir, source)
                elif case == "latest-log":
                    target = os.path.join(run_dir, "logs", "latest.log")
                    os.remove(target)
                    os.symlink(external_file, target)
                elif case == "fixture":
                    target = os.path.join(run_dir, "plugins", "Skript", "scripts",
                                          "unmanaged.sk")
                    os.remove(target)
                    os.symlink(external_file, target)
                else:
                    target = os.path.join(run_dir, "plugins", "Skript", "scripts",
                                          "evoslabs")
                    shutil.rmtree(target)
                    os.symlink(external, target)
                dest = os.path.join(tmp, "out", "linked-" + case)
                blocked = False
                try:
                    lv.copy_run_evidence(source, "linked-" + case,
                                         os.path.join(tmp, "out"), canaries={})
                except lv.BlockedError:
                    blocked = True
                self.assertTrue(blocked, "source symlink was followed: " + case)
                if os.path.exists(dest):
                    assert_tree_no_raw(self, dest,
                                       {"external": "EXTERNAL-SYMLINK-CONTENT"})

    def test_round2_focus_main_scans_console_before_print_and_sanitizes_result(self):
        previous_raw = "RAW-PREVIOUS-FOCUS-CONSOLE"
        current_raw = "RAW-CURRENT-FOCUS-CONSOLE"
        raw_by_label = {"previous": previous_raw, "current": current_raw}
        result = {
            "status": "PASS",
            "checks": [{"name": "details", "status": "PASS",
                        "detail": previous_raw + " " + current_raw}],
            "broken_result": {"errors": [{"message": previous_raw}]},
            "evos_diag_lines": [current_raw],
            "console_print_count": 1,
            "console_line6_count": 1,
        }
        stdout = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(lv, "BUILD_LIVE",
                                  os.path.join(tmp, "build", "live")), \
                mock.patch.object(lv, "EVIDENCE_RUNS",
                                  os.path.join(tmp, "evidence", "runs")), \
                mock.patch.object(lv, "run_focus_broken", return_value=result), \
                mock.patch.object(lv, "_CANARY_REGISTRY",
                                  [{"token": previous_raw}, {"token": current_raw}]), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", "1.21", "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
            summary_path = os.path.join(tmp, "build", "live", "summary.json")
            receipt_path = os.path.join(tmp, "build", "live", "summary-receipt.json")
            self.assertTrue(os.path.isfile(summary_path))
            self.assertTrue(os.path.isfile(receipt_path))
            with open(summary_path, "rb") as handle:
                summary_bytes = handle.read()
            with open(receipt_path, "rb") as handle:
                receipt_bytes = handle.read()
        self.assertEqual(1, exit_code, "raw focus console did not fail the process")
        self.assertEqual("FAIL", result.get("status"))
        self.assertEqual("FAIL", json.loads(summary_bytes).get("status"))
        assert_no_raw(self, stdout.getvalue(), raw_by_label, "focus captured stdout")
        assert_no_raw(self, json.dumps(result, default=str), raw_by_label,
                      "focus caller result")
        assert_no_raw(self, summary_bytes, raw_by_label, "focus temporary summary")
        assert_no_raw(self, receipt_bytes, raw_by_label, "focus temporary receipt")

    def test_round2_normal_main_summary_is_safe_before_and_after_write(self):
        previous_raw = "RAW-PREVIOUS-NORMAL-SUMMARY"
        current_raw = "RAW-CURRENT-NORMAL-SUMMARY"
        raw_by_label = {"previous": previous_raw, "current": current_raw}
        with tempfile.TemporaryDirectory() as tmp:
            result = {
                "row": "1.21", "run_id": "normal", "status": "PASS",
                "result_json_path": os.path.join(tmp, "result.json"),
                "checks": [{"name": "details", "status": "PASS",
                            "detail": current_raw}],
                "mock_result": {"nested": [previous_raw]},
            }
            stdout = io.StringIO()
            with mock.patch.object(lv, "BUILD_LIVE", os.path.join(tmp, "build", "live")), \
                    mock.patch.object(lv, "REPO_ROOT", tmp), \
                    mock.patch.object(lv, "run_row", return_value=result), \
                    mock.patch.object(lv, "_CANARY_REGISTRY",
                                      [{"token": previous_raw}, {"token": current_raw}]), \
                    contextlib.redirect_stdout(stdout):
                exit_code = lv.main(["--row", "1.21", "--task", "live1_21",
                                     "--mode", "async"])
            summary_path = os.path.join(tmp, "build", "live", "summary.json")
            self.assertTrue(os.path.isfile(summary_path))
            with open(summary_path, "rb") as handle:
                summary_bytes = handle.read()
            summary = json.loads(summary_bytes.decode("utf-8"))
            self.assertEqual(1, exit_code, "raw normal output did not fail the process")
            self.assertEqual("FAIL", result.get("status"))
            self.assertEqual("FAIL", summary.get("status"),
                             "summary lacked final FAIL status")
            assert_no_raw(self, summary_bytes, raw_by_label, "persisted summary")
            assert_no_raw(self, stdout.getvalue(), raw_by_label, "normal captured stdout")
            assert_no_raw(self, json.dumps(result, default=str), raw_by_label,
                          "normal caller result")

    def test_round2_focus_raw_mock_results_are_scanned_with_merged_registry(self):
        previous_raw = "RAW-PREVIOUS-FOCUS-MOCK"
        current_raw = "RAW-CURRENT-FOCUS-MOCK"
        raw_by_label = {"previous": previous_raw, "current": current_raw}
        raw_mock_result = {
            "ok": False,
            "errors": [{"path": "broken.sk", "line": 6, "severity": "error",
                        "message": "parse " + current_raw}],
            "warnings": [],
            "scripts": [{"path": "broken.sk", "status": "failed"}],
            "uncopied_mock_field": {"previous": previous_raw, "current": current_raw},
        }

        class FakeMock:
            port = 23456

            def __init__(self):
                self._results = []

            def start(self):
                return None

            def stop(self):
                return None

            def set_files(self, _files):
                return None

            def queue_job_on_request_sync(self, _job_id):
                self._results.append({"result": raw_mock_result})

            def results(self):
                return self._results

            def poll_events(self):
                return [{"jobId": None}]

        class FakeSession:
            canaries = {"token": current_raw}

            def __init__(self, *_args):
                pass

            def start(self):
                return None

            def link(self):
                return None

            def stop(self):
                return None

            def console(self):
                return "[Server thread/INFO]: clean focus console\n"

        with tempfile.TemporaryDirectory() as tmp:
            build_live = os.path.join(tmp, "build", "live")
            evidence_runs = os.path.join(tmp, "evidence", "runs")
            run_dir = make_complete_run(
                tmp, layout="core",
                run_dir_name=os.path.join("build", "live", "1.21", "focus-raw-mock"))
            plugin_jar = os.path.join(tmp, "plugin.jar")
            paper_jar = os.path.join(tmp, "paper.jar")
            skript_jar = os.path.join(tmp, "skript.jar")
            for path in (plugin_jar, paper_jar, skript_jar):
                with open(path, "wb") as handle:
                    handle.write(b"test artifact")
            descriptor = {"java": {"executable": "java", "languageVersion": 21},
                          "pluginJar": plugin_jar}
            artifacts = {"paper_path": paper_jar, "skript_path": skript_jar,
                         "paper_sha256": "a" * 64, "skript_sha256": "b" * 64}
            fake_mock_module = mock.Mock()
            fake_mock_module.LiveMockBackend = FakeMock

            def immediate_wait(_mock, predicate, timeout=0):
                return bool(predicate())

            before = source_snapshot(run_dir)
            with mock.patch.object(lv, "BUILD_LIVE", build_live), \
                    mock.patch.object(lv, "EVIDENCE_RUNS", evidence_runs), \
                    mock.patch.object(lv, "_CANARY_REGISTRY", [{"token": previous_raw}]), \
                    mock.patch.object(lv, "read_descriptor", return_value=descriptor), \
                    mock.patch.object(lv, "cross_check_descriptor"), \
                    mock.patch.object(lv, "resolve_artifacts", return_value=artifacts), \
                    mock.patch.object(lv, "_import_mock", return_value=fake_mock_module), \
                    mock.patch.object(lv, "preflight_port", return_value=25565), \
                    mock.patch.object(lv, "stage_server",
                                      return_value={"plugin_dir": os.path.join(run_dir, "core", "plugins")}), \
                    mock.patch.object(lv, "stage_plugin_jars"), \
                    mock.patch.object(lv, "read_manifest_main_class", return_value="paper.Main"), \
                    mock.patch.object(lv, "build_launch_command",
                                      return_value=(["java"], {"form": "-jar", "main_class": "paper.Main"})), \
                    mock.patch.object(lv, "ServerSession", FakeSession), \
                    mock.patch.object(lv, "wait_mock", side_effect=immediate_wait):
                result = lv.run_focus_broken("1.21", "live1_21", mode="async",
                                             run_dir_base=run_dir)
            self.assertEqual("FAIL", result.get("status"),
                             "focus raw mock fields escaped the merged raw-surface scan")
            assert_no_raw(self, json.dumps(result, default=str), raw_by_label,
                          "focus run returned result")
            dest = os.path.join(evidence_runs, "focus-raw-mock")
            assert_tree_no_raw(self, dest, raw_by_label)
            self.assertEqual(before, source_snapshot(run_dir),
                             "focus source bytes/links changed during finalization")
            with open(os.path.join(dest, "evidence-manifest.json")) as handle:
                manifest = json.load(handle)
            self.assertEqual("FAIL", manifest.get("status"))
            for entry in manifest.get("included", []):
                path = os.path.join(dest, *entry["path"].split("/"))
                self.assertEqual(lv.sha256_file(path), entry["sha256"])


def source_snapshot(root):
    """Hash regular source bytes and record links without following descendant links."""
    if not os.path.lexists(root):
        return {"@root": ("missing",)}
    if os.path.islink(root):
        return {"@root": ("link", os.readlink(root))}
    if not os.path.isdir(root):
        return {"@root": ("file", lv.sha256_file(root))}
    snapshot = {"@root": ("dir",)}
    for current, dirs, files in os.walk(root, followlinks=False):
        dirs.sort()
        for name in list(dirs) + sorted(files):
            path = os.path.join(current, name)
            rel = os.path.relpath(path, root).replace(os.sep, "/")
            if os.path.islink(path):
                snapshot[rel] = ("link", os.readlink(path))
            elif os.path.isdir(path):
                snapshot[rel] = ("dir",)
            else:
                with open(path, "rb") as handle:
                    data = handle.read()
                snapshot[rel] = ("file", len(data), hashlib.sha256(data).hexdigest())
    return snapshot


class PreliveEvidenceArchitectureTest(unittest.TestCase):
    """Binding secure-by-construction replacement proofs (RED on old finalizer)."""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.tmp = self.temp.name
        self.build_live = os.path.join(self.tmp, "build", "live")
        self.evidence_runs = os.path.join(self.tmp, "evidence", "runs")
        for name, value in (("BUILD_LIVE", self.build_live),
                            ("EVIDENCE_RUNS", self.evidence_runs)):
            patcher = mock.patch.object(lv, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        self.row = "1.21"
        self.run_id = "arch-run"
        self.run_dir = make_complete_run(
            self.tmp, run_dir_name=os.path.join("build", "live", self.row, self.run_id))
        self.dest = os.path.join(self.evidence_runs, self.run_id)
        self.result = {
            "row": self.row, "run_id": self.run_id, "run_dir": self.run_dir,
            "status": "PASS", "checks": [],
        }
        self.canaries = {"token": "RAW-ARCH-CURRENT"}

        def check(name, status, detail=""):
            if isinstance(status, bool):
                status = "PASS" if status else "FAIL"
            self.result["checks"].append(
                {"name": name, "status": status, "detail": detail})
            return status

        self.check = check

    def finalize(self):
        return lv._finalize_evidence(self.result, self.row, self.canaries, self.check)

    def assert_source_unchanged(self, before, root=None):
        root = root or self.run_dir
        after = source_snapshot(root)
        changed = sorted(set(before) | set(after))
        changed = [rel for rel in changed if before.get(rel) != after.get(rel)]
        labels = [hashlib.sha256(rel.encode("utf-8")).hexdigest()[:12]
                  for rel in changed]
        self.assertTrue(before == after, "source bytes/links changed: %s" % labels)

    def assert_destination(self, expected_status, names=("result.json",), raw_by_label=None,
                           input_state=None):
        self.assertTrue(os.path.isdir(self.dest), "authoritative destination is missing")
        for name in ("result.json", "probe-result.json"):
            path = os.path.join(self.dest, name)
            self.assertEqual(name in names, os.path.exists(path),
                             "unexpected/missing destination result name: " + name)
        payloads = []
        for name in names:
            path = os.path.join(self.dest, name)
            self.assertTrue(os.path.isfile(path), "destination result missing: " + name)
            with open(path, "rb") as handle:
                data = handle.read()
            if raw_by_label:
                assert_no_raw(self, data, raw_by_label, "destination " + name)
            payloads.append(json.loads(data.decode("utf-8")))
        manifest_path = os.path.join(self.dest, "evidence-manifest.json")
        self.assertTrue(os.path.isfile(manifest_path), "destination manifest missing")
        with open(manifest_path, "rb") as handle:
            manifest_bytes = handle.read()
        if raw_by_label:
            assert_no_raw(self, manifest_bytes, raw_by_label, "destination manifest")
        manifest = json.loads(manifest_bytes.decode("utf-8"))
        payloads.append(manifest)
        for payload in payloads:
            self.assertEqual(expected_status, payload.get("status"))
            self.assertEqual(self.dest, payload.get("evidence_copy"))
            if input_state is not None and "input_result_state" in payload:
                self.assertEqual(input_state, payload.get("input_result_state"))
        self.assertEqual(expected_status, manifest.get("overall_status"))
        included = {entry["path"]: entry["sha256"]
                    for entry in manifest.get("included", [])}
        self.assertNotIn("evidence-manifest.json", included)
        for rel, expected_hash in included.items():
            path = os.path.join(self.dest, *rel.split("/"))
            self.assertTrue(os.path.isfile(path), "manifest path missing: " + rel)
            self.assertEqual(lv.sha256_file(path), expected_hash,
                             "stale manifest hash: " + rel)
        if raw_by_label:
            assert_tree_no_raw(self, self.dest, raw_by_label)
        return payloads, manifest

    def test_architecture_clean_source_read_only_and_atomic_directory_publish(self):
        before = source_snapshot(self.run_dir)
        real_replace = os.replace
        renames = []

        def recording_replace(src, dst):
            renames.append((src, dst, os.path.isdir(src)))
            return real_replace(src, dst)

        with mock.patch.object(lv.os, "replace", side_effect=recording_replace):
            result = self.finalize()
        self.assertEqual("PASS", result.get("status"))
        self.assert_source_unchanged(before)
        self.assert_destination("PASS")
        self.assertTrue(any(os.path.abspath(dst) == os.path.abspath(self.dest)
                            and was_directory for _src, dst, was_directory in renames),
                        "per-run publication did not use atomic directory rename")

    def test_architecture_both_hint_conflict_directions_are_blocked_without_alternates(self):
        for actual, hinted in (("result.json", "probe-result.json"),
                               ("probe-result.json", "result.json")):
            with self.subTest(actual=actual, hinted=hinted):
                with tempfile.TemporaryDirectory() as tmp:
                    run_dir = make_complete_run(tmp, run_dir_name="run")
                    other = "probe-result.json" if actual == "result.json" else "result.json"
                    os.rename(os.path.join(run_dir, "result.json"),
                              os.path.join(run_dir, actual))
                    run_id = "hint-" + actual
                    dest = os.path.join(self.evidence_runs, run_id)
                    result = {"row": self.row, "run_id": run_id, "run_dir": run_dir,
                              "result_json_path": os.path.join(run_dir, hinted),
                              "status": "PASS", "checks": []}
                    before = source_snapshot(run_dir)

                    def check(name, status, detail=""):
                        result["checks"].append(
                            {"name": name, "status": status, "detail": detail})
                        return status

                    with mock.patch.object(lv, "EVIDENCE_RUNS", self.evidence_runs):
                        lv._finalize_evidence(result, self.row, {}, check)
                    self.assertEqual("BLOCKED", result.get("status"))
                    self.assertTrue(before == source_snapshot(run_dir),
                                    "hint conflict modified source or created alternate")
                    self.assertFalse(os.path.exists(os.path.join(run_dir, other)))
                    self.assertTrue(os.path.isfile(os.path.join(dest, actual)))
                    self.assertFalse(os.path.exists(os.path.join(dest, hinted)))
                    with open(os.path.join(dest, "evidence-manifest.json")) as handle:
                        manifest = json.load(handle)
                    self.assertEqual("BLOCKED", manifest.get("status"))
                    for entry in manifest.get("included", []):
                        path = os.path.join(dest, *entry["path"].split("/"))
                        self.assertEqual(lv.sha256_file(path), entry["sha256"])

    def test_architecture_isolated_same_label_source_log_leaks_are_fail(self):
        for owner in ("previous", "current"):
            with self.subTest(owner=owner):
                with tempfile.TemporaryDirectory() as tmp:
                    run_dir = make_complete_run(tmp, run_dir_name="run")
                    previous = "RAW-ARCH-PREVIOUS-LOG"
                    current = "RAW-ARCH-CURRENT-LOG"
                    raw = previous if owner == "previous" else current
                    with open(os.path.join(run_dir, "logs", "latest.log"), "a") as handle:
                        handle.write(raw + "\n")
                    run_id = "log-" + owner
                    dest = os.path.join(self.evidence_runs, run_id)
                    result = {"row": self.row, "run_id": run_id, "run_dir": run_dir,
                              "status": "PASS", "checks": []}
                    before = source_snapshot(run_dir)

                    def check(name, status, detail=""):
                        result["checks"].append(
                            {"name": name, "status": status, "detail": detail})
                        return status

                    registry = [{"token": previous}] if owner == "previous" else []
                    with mock.patch.object(lv, "_CANARY_REGISTRY", registry), \
                            mock.patch.object(lv, "EVIDENCE_RUNS", self.evidence_runs):
                        lv._finalize_evidence(result, self.row,
                                              {"token": current}, check)
                    self.assertEqual("FAIL", result.get("status"),
                                     "isolated source-log raw value was sanitized without FAIL")
                    self.assertTrue(before == source_snapshot(run_dir))
                    self.assertTrue(os.path.isdir(dest))
                    assert_tree_no_raw(self, dest, {owner: raw})
                    with open(os.path.join(dest, "evidence-manifest.json")) as handle:
                        manifest = json.load(handle)
                    self.assertEqual("FAIL", manifest.get("status"))
                    for entry in manifest.get("included", []):
                        path = os.path.join(dest, *entry["path"].split("/"))
                        self.assertEqual(lv.sha256_file(path), entry["sha256"])

    def test_architecture_isolated_same_label_preexisting_result_leaks_are_fail(self):
        for owner in ("previous", "current"):
            with self.subTest(owner=owner):
                with tempfile.TemporaryDirectory() as tmp:
                    run_dir = make_complete_run(tmp, run_dir_name="run")
                    previous = "RAW-ARCH-PREVIOUS-RESULT"
                    current = "RAW-ARCH-CURRENT-RESULT"
                    raw = previous if owner == "previous" else current
                    result_path = os.path.join(run_dir, "result.json")
                    with open(result_path, "a") as handle:
                        handle.write("\n" + raw + "\n")
                    run_id = "result-" + owner
                    dest = os.path.join(self.evidence_runs, run_id)
                    result = {"row": self.row, "run_id": run_id, "run_dir": run_dir,
                              "status": "PASS", "checks": []}
                    before = source_snapshot(run_dir)

                    def check(name, status, detail=""):
                        result["checks"].append(
                            {"name": name, "status": status, "detail": detail})
                        return status

                    registry = [{"token": previous}] if owner == "previous" else []
                    with mock.patch.object(lv, "_CANARY_REGISTRY", registry), \
                            mock.patch.object(lv, "EVIDENCE_RUNS", self.evidence_runs):
                        lv._finalize_evidence(result, self.row,
                                              {"token": current}, check)
                    self.assertEqual("FAIL", result.get("status"),
                                     "pre-existing result raw value was overwritten without FAIL")
                    self.assertTrue(before == source_snapshot(run_dir),
                                    "pre-existing forensic result bytes changed")
                    self.assertTrue(os.path.isdir(dest))
                    assert_tree_no_raw(self, dest, {owner: raw})
                    with open(os.path.join(dest, "evidence-manifest.json")) as handle:
                        manifest = json.load(handle)
                    self.assertEqual("FAIL", manifest.get("status"))

    def test_architecture_raw_plus_ambiguous_dual_is_fail_with_blocked_dual_check(self):
        probe = os.path.join(self.run_dir, "probe-result.json")
        with open(probe, "w") as handle:
            handle.write('{"status":"FAIL","raw":"%s"}\n' % self.canaries["token"])
        before = source_snapshot(self.run_dir)
        result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        checks = {c.get("name"): c.get("status") for c in result.get("checks", [])}
        self.assertEqual("BLOCKED", checks.get("evidence-input"))
        self.assert_source_unchanged(before)
        payloads, manifest = self.assert_destination(
            "FAIL", names=("result.json", "probe-result.json"),
            raw_by_label={"current": self.canaries["token"]})
        self.assertEqual(payloads[0], payloads[1])
        included = {e["path"]: e["sha256"] for e in manifest.get("included", [])}
        self.assertEqual(included.get("result.json"), included.get("probe-result.json"))

    def test_architecture_every_link_shape_finalizes_blocked_source_unchanged(self):
        for case in ("root", "latest-log", "fixture", "directory", "result"):
            with self.subTest(case=case):
                with tempfile.TemporaryDirectory() as tmp:
                    run_dir = make_complete_run(tmp, run_dir_name="run")
                    external = os.path.join(tmp, "external")
                    os.makedirs(external)
                    external_file = os.path.join(external, "content.log")
                    with open(external_file, "w") as handle:
                        handle.write("EXTERNAL-ARCH-LINK-CONTENT\n")
                    source = run_dir
                    if case == "root":
                        source = os.path.join(tmp, "root-link")
                        os.symlink(run_dir, source)
                    elif case == "latest-log":
                        target = os.path.join(run_dir, "logs", "latest.log")
                        os.remove(target)
                        os.symlink(external_file, target)
                    elif case == "fixture":
                        target = os.path.join(run_dir, "plugins", "Skript", "scripts",
                                              "unmanaged.sk")
                        os.remove(target)
                        os.symlink(external_file, target)
                    elif case == "directory":
                        target = os.path.join(run_dir, "plugins", "Skript", "scripts",
                                              "evoslabs")
                        shutil.rmtree(target)
                        os.symlink(external, target)
                    else:
                        target = os.path.join(run_dir, "result.json")
                        os.remove(target)
                        os.symlink(external_file, target)
                    run_id = "link-" + case
                    dest = os.path.join(self.evidence_runs, run_id)
                    result = {"row": self.row, "run_id": run_id, "run_dir": source,
                              "status": "PASS", "checks": []}
                    before = source_snapshot(source)
                    external_before = source_snapshot(external)

                    def check(name, status, detail=""):
                        result["checks"].append(
                            {"name": name, "status": status, "detail": detail})
                        return status

                    with mock.patch.object(lv, "EVIDENCE_RUNS", self.evidence_runs):
                        lv._finalize_evidence(result, self.row, {}, check)
                    self.assertEqual("BLOCKED", result.get("status"))
                    self.assertTrue(before == source_snapshot(source),
                                    "link shape changed source: " + case)
                    self.assertTrue(external_before == source_snapshot(external),
                                    "link shape changed external target: " + case)
                    self.assertTrue(os.path.isfile(os.path.join(dest, "result.json")))
                    with open(os.path.join(dest, "evidence-manifest.json")) as handle:
                        manifest = json.load(handle)
                    self.assertEqual("BLOCKED", manifest.get("status"))
                    assert_tree_no_raw(self, dest,
                                       {"external": "EXTERNAL-ARCH-LINK-CONTENT"})
                    for entry in manifest.get("included", []):
                        path = os.path.join(dest, *entry["path"].split("/"))
                        self.assertEqual(lv.sha256_file(path), entry["sha256"])

    def test_architecture_solo_probe_source_unchanged_destination_probe_only(self):
        plain = os.path.join(self.run_dir, "result.json")
        probe = os.path.join(self.run_dir, "probe-result.json")
        os.rename(plain, probe)
        before = source_snapshot(self.run_dir)
        result = self.finalize()
        self.assertEqual("PASS", result.get("status"))
        self.assert_source_unchanged(before)
        self.assert_destination("PASS", names=("probe-result.json",),
                                input_state="solo-probe")

    def test_architecture_missing_uses_diagnostic_result_name_and_no_source_creation(self):
        os.remove(os.path.join(self.run_dir, "result.json"))
        self.result["result_json_path"] = os.path.join(self.run_dir, "probe-result.json")
        before = source_snapshot(self.run_dir)
        result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assertEqual("missing", result.get("input_result_state"))
        self.assert_source_unchanged(before)
        self.assertFalse(os.path.exists(os.path.join(self.run_dir, "result.json")))
        self.assertFalse(os.path.exists(os.path.join(self.run_dir, "probe-result.json")))
        self.assert_destination("BLOCKED", names=("result.json",), input_state="missing")

    def test_architecture_path_collisions_are_deterministic_and_raw_fail(self):
        previous = "RAW-ARCH-COLLISION-PREVIOUS"
        current = self.canaries["token"]
        managed = os.path.join(self.run_dir, "plugins", "Skript", "scripts", "evoslabs")
        for name, raw in (("collision-" + previous + ".sk", previous),
                          ("collision-" + current + ".sk", current)):
            with open(os.path.join(managed, name), "w") as handle:
                handle.write("# " + raw + "\n")
        before = source_snapshot(self.run_dir)
        mappings = []
        for iteration in range(2):
            run_id = self.run_id if iteration == 0 else self.run_id + "-second"
            self.result.clear()
            self.result.update({
                "row": self.row, "run_id": run_id, "run_dir": self.run_dir,
                "result_json_path": os.path.join(self.run_dir, "result.json"),
                "status": "PASS", "checks": [],
            })
            self.dest = os.path.join(self.evidence_runs, run_id)
            with mock.patch.object(lv, "_CANARY_REGISTRY", [{"token": previous}]):
                result = self.finalize()
            self.assertEqual("FAIL", result.get("status"))
            self.assertTrue(before == source_snapshot(self.run_dir))
            assert_tree_no_raw(self, self.dest, {"previous": previous, "current": current})
            with open(os.path.join(self.dest, "evidence-manifest.json")) as handle:
                manifest = json.load(handle)
            collision_entries = [e for e in manifest.get("included", [])
                                 if "collision" in e.get("path", "")]
            mappings.append([(e["path"], e["sha256"]) for e in collision_entries])
            self.assertEqual(2, len(collision_entries))
            self.assertEqual(2, len({e["path"] for e in collision_entries}))
            for entry in manifest.get("included", []):
                path = os.path.join(self.dest, *entry["path"].split("/"))
                self.assertEqual(lv.sha256_file(path), entry["sha256"])
        self.assertEqual(mappings[0], mappings[1],
                         "path collision resolution was not deterministic")

    def test_architecture_preexisting_final_is_refused_without_overwrite(self):
        os.makedirs(self.dest)
        sentinel = os.path.join(self.dest, "sentinel.txt")
        with open(sentinel, "w") as handle:
            handle.write("pre-existing-final\n")
        before_final = source_snapshot(self.dest)
        before_source = source_snapshot(self.run_dir)
        raised = None
        try:
            self.finalize()
        except Exception as exc:  # current harness returns; architecture must abort
            raised = exc
        self.assertIsNotNone(raised, "pre-existing final was overwritten/accepted")
        self.assertEqual("EvidencePublicationAbort", type(raised).__name__)
        self.assertTrue(before_final == source_snapshot(self.dest))
        self.assertTrue(before_source == source_snapshot(self.run_dir))
        assert_no_raw(self, str(raised), {"current": self.canaries["token"]},
                      "pre-existing-final exception")

    def test_architecture_initial_raw_writer_recovers_in_terminal_staging(self):
        before = source_snapshot(self.run_dir)
        real_write = lv.write_result_json
        calls = []

        def raw_once(path, text):
            calls.append(path)
            if (os.path.abspath(self.evidence_runs) in os.path.abspath(path)
                    and len([p for p in calls
                             if os.path.abspath(self.evidence_runs) in os.path.abspath(p)]) == 1):
                return real_write(path, text + "\n" + self.canaries["token"])
            return real_write(path, text)

        with mock.patch.object(lv, "write_result_json", side_effect=raw_once):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        self.assert_source_unchanged(before)
        self.assert_destination("FAIL", raw_by_label={"current": self.canaries["token"]})
        self.assertTrue(any("terminal" in path for path in calls),
                        "fresh terminal staging was not used")

    def test_architecture_stale_initial_writer_recovers_with_blocked_and_fresh_hashes(self):
        before = source_snapshot(self.run_dir)
        real_write = lv.write_result_json
        calls = []

        def stale_once(path, text):
            calls.append(path)
            if (os.path.abspath(self.evidence_runs) in os.path.abspath(path)
                    and len([p for p in calls
                             if os.path.abspath(self.evidence_runs) in os.path.abspath(p)]) == 1):
                return real_write(path, "STALE-NONRAW-BYTES")
            return real_write(path, text)

        with mock.patch.object(lv, "write_result_json", side_effect=stale_once):
            result = self.finalize()
        self.assertEqual("BLOCKED", result.get("status"))
        self.assert_source_unchanged(before)
        self.assert_destination("BLOCKED")
        self.assertTrue(any("terminal" in path for path in calls))

    def test_architecture_last_initial_observation_leak_drives_terminal_fail(self):
        before = source_snapshot(self.run_dir)
        real_replace = os.replace
        directory_renames = []

        def inject_after_first_directory_rename(src, dst):
            result = real_replace(src, dst)
            if os.path.isdir(dst) and os.path.abspath(dst) == os.path.abspath(self.dest):
                directory_renames.append((src, dst))
                if len(directory_renames) == 1:
                    with open(os.path.join(dst, "late-observation"), "w") as handle:
                        handle.write(self.canaries["token"])
            return result

        with mock.patch.object(lv.os, "replace", side_effect=inject_after_first_directory_rename):
            result = self.finalize()
        self.assertEqual("FAIL", result.get("status"))
        self.assertGreaterEqual(len(directory_renames), 2,
                                "last initial leak did not cause fresh terminal publication")
        self.assert_source_unchanged(before)
        self.assert_destination("FAIL", raw_by_label={"current": self.canaries["token"]})

    def test_architecture_terminal_fault_aborts_without_authoritative_output(self):
        before = source_snapshot(self.run_dir)
        real_replace = os.replace

        def fail_directory_publication(src, dst):
            if os.path.isdir(src) and os.path.abspath(dst) == os.path.abspath(self.dest):
                raise OSError("injected terminal directory fault")
            return real_replace(src, dst)

        raised = None
        with mock.patch.object(lv.os, "replace", side_effect=fail_directory_publication):
            try:
                self.finalize()
            except Exception as exc:
                raised = exc
        self.assertIsNotNone(raised, "terminal publication fault was ignored")
        self.assertEqual("EvidencePublicationAbort", type(raised).__name__)
        self.assertFalse(os.path.exists(self.dest),
                         "terminal fault left an authoritative destination")
        self.assert_source_unchanged(before)
        assert_no_raw(self, str(raised), {"current": self.canaries["token"]},
                      "terminal-fault exception")

    def _architecture_artifacts(self):
        plugin = os.path.join(self.tmp, "plugin.jar")
        paper = os.path.join(self.tmp, "paper.jar")
        skript = os.path.join(self.tmp, "skript.jar")
        for path in (plugin, paper, skript):
            with open(path, "wb") as handle:
                handle.write(b"architecture-test-artifact")
        descriptor = {"java": {"executable": "java", "languageVersion": 21},
                      "pluginJar": plugin}
        artifacts = {
            "paper_path": paper, "skript_path": skript,
            "paper_sha256": lv.sha256_file(paper), "skript_sha256": lv.sha256_file(skript),
            "paper_size": os.path.getsize(paper), "skript_size": os.path.getsize(skript),
        }
        return descriptor, artifacts

    @contextlib.contextmanager
    def _focus_dependencies(self, run_dir, current_raw, mock_result,
                            real_freshness=False, stage_callback=None):
        descriptor, artifacts = self._architecture_artifacts()
        mutable = (os.path.join(run_dir, "core") if real_freshness else
                   os.path.join(self.tmp, "focus-mutable"))
        plugin_dir = os.path.join(mutable, "plugins", "EvosLabs")
        managed = os.path.join(mutable, "plugins", "Skript", "scripts", "evoslabs")
        if not real_freshness:
            os.makedirs(plugin_dir, exist_ok=True)
            os.makedirs(managed, exist_ok=True)
        holder = {}

        class FakeMock:
            port = 23456
            base_url = "http://127.0.0.1:23456"

            def __init__(self):
                self._results = []
                holder["mock"] = self

            def start(self):
                return None

            def stop(self):
                return None

            def set_files(self, _files):
                return None

            def queue_job_on_request_sync(self, job_id):
                self._results.append({"jobId": job_id, "result": mock_result})

            def results(self):
                return self._results

            def poll_events(self):
                return [{"jobId": None}]

            def revoked(self):
                return []

        class FakeSession:
            def __init__(self, *_args):
                self.canaries = {}

            def start(self):
                return None

            def stop(self):
                return None

            def link(self):
                self.canaries = {"code": "CODE-" + current_raw, "token": current_raw}
                with open(os.path.join(plugin_dir, "server-token"), "w") as handle:
                    handle.write(current_raw)

            def console(self):
                return ("EvosLabs Skript bridge=modern version=2.9.0\n"
                        "Linked. Project id: local\nConfiguration reloaded.\n"
                        "Server unlinked.\n")

            def wait_console(self, _substring, _timeout):
                return True

            def send(self, command):
                if command == "evos unlink":
                    try:
                        os.remove(os.path.join(plugin_dir, "server-token"))
                    except OSError:
                        pass

        fake_module = mock.Mock()
        fake_module.LiveMockBackend = FakeMock

        def immediate_wait(_mock, predicate, timeout=0, interval=0):
            return bool(predicate())

        staged = {"plugin_dir": plugin_dir, "managed_root": managed,
                  "scripts_dir": os.path.dirname(managed)}
        with contextlib.ExitStack() as stack:
            replacements = (
                    ("read_descriptor", mock.Mock(return_value=descriptor)),
                    ("cross_check_descriptor", mock.Mock()),
                    ("resolve_artifacts", mock.Mock(return_value=artifacts)),
                    ("_import_mock", mock.Mock(return_value=fake_module)),
                    ("preflight_port", mock.Mock(side_effect=[25565, 25566])),
                    ("stage_server", mock.Mock(return_value=staged)),
                    ("stage_plugin_jars", mock.Mock(return_value={
                        "plugin_sha256": lv.sha256_file(descriptor["pluginJar"]),
                        "skript_sha256": artifacts["skript_sha256"]})),
                    ("read_manifest_main_class", mock.Mock(return_value="paper.Main")),
                    ("build_launch_command", mock.Mock(return_value=(
                        ["java"], {"form": "jar", "main_class": "paper.Main"}))),
                    ("ServerSession", FakeSession),
                    ("wait_mock", mock.Mock(side_effect=immediate_wait)),
                    ("require_fresh_dir", mock.Mock()),
                    ("time.strftime", mock.Mock(return_value="20260101-000000")))
            if real_freshness:
                replacements = tuple(item for item in replacements
                                     if item[0] != "require_fresh_dir")
            if stage_callback is not None:
                replacements = tuple(
                    (target, stage_callback if target == "stage_server" else replacement)
                    for target, replacement in replacements)
            for target, replacement in replacements:
                if target == "time.strftime":
                    stack.enter_context(mock.patch.object(lv.time, "strftime", replacement))
                else:
                    stack.enter_context(mock.patch.object(lv, target, replacement))
            yield holder

    @contextlib.contextmanager
    def _normal_dependencies(self, run_dir, current_raw,
                             real_freshness=False, stage_callback=None):
        descriptor, artifacts = self._architecture_artifacts()
        mutable = (os.path.join(run_dir, "core") if real_freshness else
                   os.path.join(self.tmp, "normal-mutable"))
        plugin_dir = os.path.join(mutable, "plugins", "EvosLabs")
        scripts_dir = os.path.join(mutable, "plugins", "Skript", "scripts")
        managed = os.path.join(scripts_dir, "evoslabs")
        backups = os.path.join(plugin_dir, "backups")
        if not real_freshness:
            os.makedirs(managed, exist_ok=True)
            os.makedirs(backups, exist_ok=True)
            with open(os.path.join(scripts_dir, "unmanaged.sk"), "w") as handle:
                handle.write("# unmanaged\n")
        holder = {"revoked": set(), "token": None}

        def result_for(job_id):
            scripts = {
                "job-initial": [{"path": "valid.sk", "status": "loaded"},
                                {"path": "delete.sk", "status": "loaded"}],
                "job-update": [{"path": "valid.sk", "status": "loaded"}],
                "job-local-edit": [{"path": "local-edit.sk", "status": "backed_up"}],
                "job-delete": [{"path": "delete.sk", "status": "removed"}],
                "job-broken": [{"path": "broken.sk", "status": "failed"}],
            }.get(job_id, [])
            errors = ([{"path": "broken.sk", "line": 6, "severity": "error",
                        "message": "expected parse diagnostic"}]
                      if job_id == "job-broken" else [])
            return {"ok": job_id != "job-broken", "scripts": scripts,
                    "errors": errors, "warnings": []}

        class FakeMock:
            port = 23456
            base_url = "http://127.0.0.1:23456"

            def __init__(self):
                self._results = []
                holder["mock"] = self

            def start(self):
                return None

            def stop(self):
                return None

            def set_files(self, _files):
                return None

            def queue_job_on_request_sync(self, job_id):
                if job_id == "job-initial":
                    for name in ("valid.sk", "delete.sk", "local-edit.sk"):
                        with open(os.path.join(managed, name), "w") as handle:
                            handle.write("# staged " + name + "\n")
                elif job_id == "job-local-edit":
                    os.makedirs(backups, exist_ok=True)
                    with open(os.path.join(backups, "local-edit.sk"), "w") as handle:
                        handle.write("# backup\n")
                elif job_id == "job-delete":
                    try:
                        os.remove(os.path.join(managed, "delete.sk"))
                    except OSError:
                        pass
                self._results.append({"jobId": job_id, "result": result_for(job_id)})

            def results(self):
                return self._results

            def poll_events(self):
                return [{"jobId": None}]

            def claim_events(self):
                return []

            def revoked(self):
                return sorted(holder["revoked"])

        class FakeSession:
            def __init__(self, *_args):
                self.canaries = {}

            def start(self):
                return None

            def stop(self):
                return None

            def link(self):
                self.canaries = {"code": "CODE-" + current_raw, "token": current_raw}
                holder["token"] = current_raw
                with open(os.path.join(plugin_dir, "server-token"), "w") as handle:
                    handle.write(current_raw)

            def console(self):
                return ("EvosLabs Skript bridge=modern version=2.9.0\n"
                        "Linked. Project id: local\nConfiguration reloaded.\n"
                        "Server unlinked.\n")

            def wait_console(self, _substring, _timeout):
                return True

            def send(self, command):
                if command == "evos unlink":
                    try:
                        os.remove(os.path.join(plugin_dir, "server-token"))
                    except OSError:
                        pass
                    if holder["token"]:
                        holder["revoked"].add(hashlib.sha256(
                            holder["token"].encode("utf-8")).hexdigest())

        fake_module = mock.Mock()
        fake_module.LiveMockBackend = FakeMock

        def immediate_wait(_mock, predicate, timeout=0, interval=0):
            return bool(predicate())

        staged = {"plugin_dir": plugin_dir, "managed_root": managed,
                  "scripts_dir": scripts_dir}
        with contextlib.ExitStack() as stack:
            replacements = (
                    ("read_descriptor", mock.Mock(return_value=descriptor)),
                    ("cross_check_descriptor", mock.Mock()),
                    ("resolve_artifacts", mock.Mock(return_value=artifacts)),
                    ("_import_mock", mock.Mock(return_value=fake_module)),
                    ("preflight_port", mock.Mock(side_effect=[25565, 25566])),
                    ("stage_server", mock.Mock(return_value=staged)),
                    ("stage_plugin_jars", mock.Mock(return_value={
                        "plugin_sha256": lv.sha256_file(descriptor["pluginJar"]),
                        "skript_sha256": artifacts["skript_sha256"]})),
                    ("read_manifest_main_class", mock.Mock(return_value="paper.Main")),
                    ("build_launch_command", mock.Mock(return_value=(
                        ["java"], {"form": "jar", "main_class": "paper.Main"}))),
                    ("ServerSession", FakeSession),
                    ("wait_mock", mock.Mock(side_effect=immediate_wait)),
                    ("require_fresh_dir", mock.Mock()),
                    ("time.strftime", mock.Mock(return_value="20260101-000000")))
            if real_freshness:
                replacements = tuple(item for item in replacements
                                     if item[0] != "require_fresh_dir")
            if stage_callback is not None:
                replacements = tuple(
                    (target, stage_callback if target == "stage_server" else replacement)
                    for target, replacement in replacements)
            for target, replacement in replacements:
                if target == "time.strftime":
                    stack.enter_context(mock.patch.object(lv.time, "strftime", replacement))
                else:
                    stack.enter_context(mock.patch.object(lv, target, replacement))
            yield holder

    def _prepare_main_run(self, focus, with_result=True, clock="20260101-000000"):
        run_id = (("focus-broken-" if focus else "") + clock + "-%d"
                  % os.getpid())
        run_dir = os.path.join(self.build_live, self.row, run_id)
        make_complete_run(self.tmp, layout="core", with_result=with_result,
                          run_dir_name=run_dir)
        self.run_id = run_id
        self.run_dir = run_dir
        self.dest = os.path.join(self.evidence_runs, run_id)
        return run_dir

    def _capture_later_outputs(self):
        """Read both later outputs from disk; never reuse captured bytes here."""
        captured = {}
        for name in ("summary.json", "summary-receipt.json"):
            path = os.path.join(self.build_live, name)
            self.assertTrue(os.path.isfile(path) and not os.path.islink(path),
                            "later output is missing or not a regular file: " + name)
            with open(path, "rb") as handle:
                captured[name] = handle.read()
        return captured

    def _assert_no_durable_later_hash_claim(self, payload, surface):
        """ABORTED later metadata makes no hash claim; per-run history is separate."""
        def walk(value, path="", per_run_history=False):
            if isinstance(value, dict):
                for key, item in value.items():
                    child = path + "/" + str(key)
                    normalized = str(key).lower()
                    self.assertNotEqual(
                        "summary_sha256", normalized,
                        "ABORTED output contains summary_sha256 anywhere: %s %s"
                        % (surface, child))
                    # Committed per-run rows/receipts retain their own independently
                    # verified result/tree hashes. They are not a durability claim for
                    # these aborted later summary/receipt bytes, but summary_sha256 is
                    # still forbidden even inside that history.
                    history = per_run_history or (not path and key in ("rows", "receipts"))
                    self.assertFalse(
                        not history and any(marker in normalized
                                            for marker in ("hash", "sha256", "digest")),
                        "ABORTED later output contains a durable hash claim: %s %s"
                        % (surface, child))
                    walk(item, child, history)
            elif isinstance(value, list):
                for index, item in enumerate(value):
                    walk(item, path + "/%d" % index, per_run_history)
        walk(payload)

    def _assert_later_outputs(self, captured, expected_status, raw_by_label=None,
                              publication=None, console=None):
        """Compare captured bytes with a fresh disk readback and verify receipt semantics."""
        disk = self._capture_later_outputs()
        names = {"summary.json", "summary-receipt.json"}
        self.assertEqual(names, set(captured))
        self.assertEqual(names, set(disk))
        # These hashes come only from the independent post-main disk readback.
        disk_hashes = {name: hashlib.sha256(data).hexdigest()
                       for name, data in disk.items()}
        payloads = {}
        for name in ("summary.json", "summary-receipt.json"):
            self.assertEqual(captured[name], disk[name],
                             "later output changed after capture: " + name)
            if raw_by_label:
                assert_no_raw(self, disk[name], raw_by_label, name)
            payloads[name] = json.loads(disk[name].decode("utf-8"))
            payload = payloads[name]
            self.assertEqual(expected_status, payload.get("status"), name)
            if "overall_status" in payload:
                self.assertEqual(expected_status, payload.get("overall_status"), name)

        summary = payloads["summary.json"]
        receipt = payloads["summary-receipt.json"]
        run_tag = summary.get("run_tag")
        self.assertTrue(run_tag)
        self.assertEqual(run_tag, receipt.get("run_tag"))
        actual_publication = summary.get("summary_publication")
        self.assertEqual(actual_publication, receipt.get("summary_publication"))
        if publication is not None:
            self.assertEqual(publication, actual_publication)
        if actual_publication == "COMMIT":
            self.assertIn("summary_sha256", receipt)
            self.assertEqual(disk_hashes["summary.json"], receipt.get("summary_sha256"),
                             "COMMIT receipt does not hash the actual summary disk bytes")
        elif actual_publication == "ABORTED":
            for name, payload in payloads.items():
                self.assertEqual("ABORTED", payload.get("summary_publication"), name)
                self.assertNotIn("summary_sha256", payload)
                self._assert_no_durable_later_hash_claim(payload, name)
        else:
            self.fail("unknown later summary publication state: %r" % actual_publication)
        if console is not None:
            assert_no_raw(self, console, raw_by_label or {}, "later-output captured console")
        return summary, receipt, disk_hashes

    def assert_summary(self, expected_status, raw_by_label=None):
        # Capture once, then independently re-read both files in the assertion helper.
        captured = self._capture_later_outputs()
        summary, receipt, _hashes = self._assert_later_outputs(
            captured, expected_status, raw_by_label)
        return summary, receipt

    def _producer_target(self):
        """Same behavioral probe against the pre-rename RED and fixed GREEN trees."""
        return ("_produce_scenario_input" if hasattr(lv, "_produce_scenario_input")
                else "_produce_forensic_result")

    def _observe_main_producer(self, focus, with_result=False, raw_producer=False,
                               disable_producer=False):
        """Drive real main/finalizer paths and record producer/scan/output ordering."""
        counter = getattr(self, "_boundary_observation_counter", 0) + 1
        self._boundary_observation_counter = counter
        clock = "20260101-000000-boundary-%d" % counter
        run_dir = self._prepare_main_run(focus, with_result=with_result, clock=clock)
        current = self.canaries["token"]
        message = "parse " + current if raw_producer else "parse"
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": message}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        result_path = os.path.join(run_dir, "result.json")
        probe_path = os.path.join(run_dir, "probe-result.json")
        events = []
        holder = {}
        producer_name = self._producer_target()
        real_producer = getattr(lv, producer_name)
        real_snapshot = lv._snapshot_source
        real_scan = lv._scan_bytes
        real_publish = lv._publish_attempt
        real_finish = lv._finish_main_outputs

        def producer_probe(result, *args, **kwargs):
            holder["result"] = result
            holder["producer_hint_before"] = result.get("result_json_path")
            holder["producer_checks_before"] = [
                {"name": c.get("name"), "status": c.get("status")}
                for c in result.get("checks", [])]
            events.append(("producer-before", os.path.lexists(result_path)))
            if disable_producer:
                events.append(("producer-disabled", os.path.lexists(result_path)))
                holder["produced_source"] = source_snapshot(run_dir)
                return None
            returned = real_producer(result, *args, **kwargs)
            checks = [{"name": c.get("name"), "status": c.get("status")}
                      for c in result.get("checks", [])]
            events.append(("producer-after", os.path.lexists(result_path),
                           bool(result.get("result_json_path")), checks))
            holder["produced_source"] = source_snapshot(run_dir)
            return returned

        def snapshot_probe(source_dir, hint, *args, **kwargs):
            snapshot = real_snapshot(source_dir, hint, *args, **kwargs)
            events.append(("snapshot", snapshot["result_state"],
                           list(snapshot["result_names"]), bool(hint)))
            holder.setdefault("snapshots", []).append(snapshot)
            return snapshot

        def scan_probe(data, canaries, surface):
            leaks = real_scan(data, canaries, surface)
            if (os.path.isfile(result_path) and not os.path.islink(result_path)
                    and "result.json" in str(surface)):
                with open(result_path, "rb") as handle:
                    source_bytes = handle.read()
                if data == source_bytes:
                    result = holder.get("result") or {}
                    events.append(("result-scan",
                                   bool(result.get("result_json_path")), bool(leaks)))
            return leaks

        def publish_probe(*args, **kwargs):
            events.append(("publish", args[5] if len(args) > 5 else kwargs.get("mode")))
            return real_publish(*args, **kwargs)

        def finish_probe(*args, **kwargs):
            events.append(("later-output",))
            return real_finish(*args, **kwargs)

        before = source_snapshot(run_dir)
        stdout = io.StringIO()
        exit_code = None
        with contextlib.ExitStack() as stack:
            for target, replacement in (
                    (producer_name, producer_probe),
                    ("_snapshot_source", snapshot_probe),
                    ("_scan_bytes", scan_probe),
                    ("_publish_attempt", publish_probe),
                    ("_finish_main_outputs", finish_probe)):
                stack.enter_context(mock.patch.object(lv, target, replacement))
            dependencies = (self._focus_dependencies(run_dir, current, mock_result)
                            if focus else self._normal_dependencies(run_dir, current))
            stack.enter_context(dependencies)
            stack.enter_context(mock.patch.object(lv.time, "strftime", return_value=clock))
            stack.enter_context(contextlib.redirect_stdout(stdout))
            argv = (["--row", self.row, "--task", "live1_21", "--mode", "sync"]
                    if not focus else
                    ["--row", self.row, "--task", "live1_21", "--focus", "broken",
                     "--mode", "async"])
            try:
                exit_code = lv.main(argv)
            except Exception as exc:
                holder["raised"] = type(exc).__name__
        later = {}
        for name in ("summary.json", "summary-receipt.json"):
            path = os.path.join(self.build_live, name)
            if os.path.isfile(path):
                with open(path, "rb") as handle:
                    later[name] = handle.read()
        destination_result = os.path.join(self.dest, "result.json")
        destination_bytes = None
        if os.path.isfile(destination_result):
            with open(destination_result, "rb") as handle:
                destination_bytes = handle.read()
        return {
            "run_dir": run_dir, "result_path": result_path, "probe_path": probe_path,
            "before": before, "produced": holder.get("produced_source"),
            "after": source_snapshot(run_dir), "events": events,
            "snapshots": holder.get("snapshots", []), "raised": holder.get("raised"),
            "exit_code": exit_code, "stdout": stdout.getvalue(), "later": later,
            "destination_bytes": destination_bytes, "result": holder.get("result"),
            "producer_hint_before": holder.get("producer_hint_before"),
            "producer_checks_before": holder.get("producer_checks_before"),
            "current": current,
        }

    def _real_main_observer(self, focus=True, setup=None, stage_observer=None,
                            producer_observer=None, precreate=False):
        """Actual main with REAL require_fresh_dir and post-freshness staging."""
        counter = getattr(self, "_real_proof_counter", 0) + 1
        self._real_proof_counter = counter
        clock = "20260202-000000-real-%d" % counter
        run_id = (("focus-broken-" if focus else "") + clock + "-%d" % os.getpid())
        run_dir = os.path.join(self.build_live, self.row, run_id)
        self.run_id, self.run_dir = run_id, run_dir
        self.dest = os.path.join(self.evidence_runs, run_id)
        result_path = os.path.join(run_dir, "result.json")
        case = {
            "focus": focus, "run_id": run_id, "run_dir": run_dir,
            "result_path": result_path,
            "probe_path": os.path.join(run_dir, "probe-result.json"),
            "dest": self.dest, "events": [], "external_roots": [],
            "proof_lines": [], "current": self.canaries["token"],
            "mock_result": {"ok": False, "errors": [
                {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
                "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]},
        }
        if precreate:
            os.makedirs(run_dir)
        if setup is not None:
            setup(case)
        case["before"] = source_snapshot(run_dir)
        case["external_before"] = {root: source_snapshot(root)
                                   for root in case["external_roots"]}
        holder = {}
        producer_name = self._producer_target()
        real_producer = getattr(lv, producer_name)
        real_snapshot = lv._snapshot_source
        real_publish = lv._publish_attempt
        real_finish = lv._finish_main_outputs
        real_handoff = lv._complete_evidence_handoff
        real_emit = lv._emit_console
        real_write_json = lv.write_json

        def stage_callback(core_dir, _mock_port, _server_port, _skript_jar,
                           loader_thread_size, _plugin_jar_name):
            case["events"].append(("stage-before", os.path.isdir(run_dir),
                                   os.path.lexists(core_dir)))
            staged = stage_baseline_after_freshness(core_dir, loader_thread_size)
            if stage_observer is not None:
                replacement = stage_observer(case, core_dir, staged)
                if replacement is not None:
                    staged = replacement
            case["events"].append(("stage-after", os.path.isdir(core_dir)))
            return staged

        def producer_probe(result, *args, **kwargs):
            holder["result"] = result
            run_dir_value = result.get("run_dir") or ""
            case["producer_hint_before"] = result.get("result_json_path")
            case["producer_checks_before"] = [
                {"name": c.get("name"), "status": c.get("status"), "detail": c.get("detail")}
                for c in result.get("checks", [])]
            case["events"].append(("producer-before", os.path.lexists(result_path),
                                   run_dir_value))
            case["producer_source_before"] = source_snapshot(run_dir)
            if not run_dir_value and producer_observer is None:
                # Freshness rejected before result["run_dir"] assignment. Observe
                # the real no-op producer call, including zero file-open/write attempts.
                open_attempts = []
                real_open = builtins.open

                def observing_open(path, open_mode="r", *open_args, **open_kwargs):
                    open_attempts.append(open_mode)
                    return real_open(path, open_mode, *open_args, **open_kwargs)

                with mock.patch.object(builtins, "open", side_effect=observing_open):
                    returned = real_producer(result, *args, **kwargs)
                case["producer_open_attempts"] = len(open_attempts)
                case["events"].append(("producer-open-attempts", len(open_attempts)))
            elif producer_observer is None:
                returned = real_producer(result, *args, **kwargs)
                case["producer_open_attempts"] = None
            else:
                returned = producer_observer(case, real_producer, result, *args, **kwargs)
                case["producer_open_attempts"] = None
            case["producer_return_status"] = getattr(returned, "status", None)
            case["producer_hint_after"] = result.get("result_json_path")
            case["producer_status_after"] = result.get("status")
            case["producer_checks_after"] = [
                {"name": c.get("name"), "status": c.get("status"), "detail": c.get("detail")}
                for c in result.get("checks", [])]
            case["events"].append(("producer-after", os.path.lexists(result_path),
                                   bool(result.get("result_json_path")), result.get("status")))
            case["produced"] = source_snapshot(run_dir)
            return returned

        def snapshot_probe(source_dir, hint, *args, **kwargs):
            snapshot = real_snapshot(source_dir, hint, *args, **kwargs)
            case["events"].append(("snapshot", snapshot["result_state"],
                                   list(snapshot["result_names"]), bool(hint),
                                   list(snapshot["errors"])))
            holder.setdefault("snapshots", []).append(snapshot)
            return snapshot

        def publish_probe(*args, **kwargs):
            case["events"].append(("publish", args[5] if len(args) > 5 else kwargs.get("mode")))
            return real_publish(*args, **kwargs)

        def finish_probe(*args, **kwargs):
            case["events"].append(("later-output",))
            return real_finish(*args, **kwargs)

        def handoff_probe(result, *args, **kwargs):
            holder["result"] = result
            case["events"].append(("handoff-before", result.get("run_dir") or "",
                                   result.get("status")))
            returned = real_handoff(result, *args, **kwargs)
            case["events"].append(("handoff-after", result.get("run_dir") or "",
                                   result.get("status")))
            return returned

        def console_probe(lines, canaries):
            case["events"].append(("console",))
            return real_emit(lines, canaries)

        def write_json_probe(path, payload, *args, **kwargs):
            case["events"].append(("later-json", os.path.basename(path)))
            return real_write_json(path, payload, *args, **kwargs)

        stdout = io.StringIO()
        exit_code = None
        with contextlib.ExitStack() as stack:
            for target, replacement in (
                    (producer_name, producer_probe),
                    ("_snapshot_source", snapshot_probe),
                    ("_publish_attempt", publish_probe),
                    ("_finish_main_outputs", finish_probe),
                    ("_complete_evidence_handoff", handoff_probe),
                    ("_emit_console", console_probe),
                    ("write_json", write_json_probe)):
                stack.enter_context(mock.patch.object(lv, target, replacement))
            dependencies = (
                self._focus_dependencies(run_dir, case["current"], case["mock_result"],
                                         real_freshness=True, stage_callback=stage_callback)
                if focus else
                self._normal_dependencies(run_dir, case["current"], real_freshness=True,
                                          stage_callback=stage_callback))
            stack.enter_context(dependencies)
            stack.enter_context(mock.patch.object(lv.time, "strftime", return_value=clock))
            stack.enter_context(contextlib.redirect_stdout(stdout))
            argv = (["--row", self.row, "--task", "live1_21", "--mode", "sync"]
                    if not focus else
                    ["--row", self.row, "--task", "live1_21", "--focus", "broken",
                     "--mode", "async"])
            try:
                exit_code = lv.main(argv)
            except Exception as exc:
                holder["raised"] = type(exc).__name__
        result = holder.get("result")
        if result is not None and result.get("evidence_copy"):
            case["dest"] = result["evidence_copy"]
            self.dest = result["evidence_copy"]
        case.update({
            "result": result, "raised": holder.get("raised"),
            "snapshots": holder.get("snapshots", []), "exit_code": exit_code,
            "stdout": stdout.getvalue(), "after": source_snapshot(run_dir),
            "external_after": {root: source_snapshot(root)
                               for root in case["external_roots"]},
        })
        case["destination_tree"] = (source_snapshot(case["dest"])
                                    if os.path.lexists(case["dest"]) else {})
        for key, relative in (("destination_result_bytes", "result.json"),
                              ("destination_probe_bytes", "probe-result.json"),
                              ("manifest_bytes", "evidence-manifest.json")):
            path = os.path.join(case["dest"], relative)
            if os.path.isfile(path):
                with open(path, "rb") as handle:
                    case[key] = handle.read()
        # First post-main capture. _assert_real_later independently re-reads these
        # files and compares exact bytes before computing any comparison hash.
        case["later"] = {}
        for name in ("summary.json", "summary-receipt.json"):
            path = os.path.join(self.build_live, name)
            if os.path.isfile(path):
                with open(path, "rb") as handle:
                    data = handle.read()
                case["later"][name] = data
        for line in case["proof_lines"]:
            self.assertFalse(raw_labels(line, {"current": case["current"]}),
                             "raw value in sanitized inode proof line")
            print(line)
        return case

    def _producer_fault_observer(self, mode):
        def observe(case, real_producer, result, *args, **kwargs):
            return self._invoke_producer_fault(case, real_producer, result, mode,
                                               *args, **kwargs)
        return observe

    def _invoke_producer_fault(self, case, real_producer, result, mode,
                               *args, **kwargs):
        """Inject one producer-scoped fault; record only inode/hash metadata."""
        result_path = case["result_path"]
        real_open = builtins.open
        real_remove = os.remove
        case["fault_identities"] = {}

        def identity(path):
            stat = os.lstat(path)
            return stat.st_dev, stat.st_ino

        def record(label, path):
            dev, ino = identity(path)
            case["fault_identities"][label] = (dev, ino)
            case["proof_lines"].append("PROOF %s dev=%d ino=%d" % (label, dev, ino))
            return dev, ino

        class WriteFailHandle:
            def __init__(self, handle):
                self.handle = handle

            def fileno(self):
                return self.handle.fileno()

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return self.handle.__exit__(*exc)

            def write(self, data):
                self.handle.write(data[:1])
                self.handle.flush()
                dev, ino = identity(result_path)
                case["events"].append(("producer-write-fault", dev, ino))
                raise OSError("injected producer write fault")

        class ReadbackHandle:
            def __init__(self, handle):
                self.handle = handle

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return self.handle.__exit__(*exc)

            def read(self):
                data = self.handle.read()
                if mode == "replace":
                    replacement = b'{"status":"BLOCKED","authoritative":"appeared"}\n'
                    temporary = result_path + ".appeared-%d" % os.getpid()
                    with real_open(temporary, "xb") as handle:
                        handle.write(replacement)
                    original = identity(result_path)
                    os.replace(temporary, result_path)
                    replaced = record("replacement", result_path)
                    case["replacement_bytes"] = replacement
                    case["replacement_hash"] = hashlib.sha256(replacement).hexdigest()
                    case["events"].append(("producer-replaced", original, replaced))
                    case["proof_lines"].append(
                        "PROOF replacement-sha256=" + case["replacement_hash"])
                else:
                    case["events"].append(("producer-readback-mismatch",))
                return data + b" "

        def open_proxy(path, open_mode="r", *open_args, **open_kwargs):
            if os.path.abspath(os.fspath(path)) != os.path.abspath(result_path):
                return real_open(path, open_mode, *open_args, **open_kwargs)
            handle = real_open(path, open_mode, *open_args, **open_kwargs)
            if open_mode == "xb":
                record("created", result_path)
                case["events"].append(("producer-created",))
                if mode in ("write", "cleanup", "cleanup_prior_fail"):
                    return WriteFailHandle(handle)
                return handle
            if open_mode == "rb" and mode in ("readback", "replace"):
                return ReadbackHandle(handle)
            return handle

        def remove_proxy(path):
            if os.path.abspath(os.fspath(path)) == os.path.abspath(result_path):
                if mode in ("cleanup", "cleanup_prior_fail"):
                    dev, ino = identity(result_path)
                    case["events"].append(("producer-cleanup-fault", dev, ino))
                    raise OSError("injected producer cleanup fault")
                if os.path.lexists(result_path):
                    record("removed", result_path)
                    case["events"].append(("producer-cleanup-remove",))
            return real_remove(path)

        with contextlib.ExitStack() as stack:
            stack.enter_context(mock.patch.object(builtins, "open", side_effect=open_proxy))
            stack.enter_context(mock.patch.object(os, "remove", side_effect=remove_proxy))
            returned = real_producer(result, *args, **kwargs)
        case["proof_lines"].append("PROOF fault-mode=" + mode)
        return returned

    def _assert_producer_fault_order(self, case, fault_event):
        names = [event[0] for event in case["events"]]
        fault_index = names.index(fault_event)
        self.assertLess(fault_index, names.index("producer-after"))
        for output in ("publish", "later-output", "later-json", "console"):
            if output in names:
                self.assertLess(fault_index, names.index(output),
                                "evidence output preceded producer fault: " + output)

    def _assert_real_destination(self, case, status, input_state=None,
                                 names=("result.json",)):
        dest = case["dest"]
        self.assertTrue(os.path.isdir(dest) and not os.path.islink(dest))
        for name in ("result.json", "probe-result.json"):
            self.assertEqual(name in names, os.path.exists(os.path.join(dest, name)))
        payload = json.loads(case["destination_result_bytes"].decode("utf-8"))
        manifest = json.loads(case["manifest_bytes"].decode("utf-8"))
        for artifact in (payload, manifest):
            self.assertEqual(status, artifact.get("status"))
            self.assertEqual(dest, artifact.get("evidence_copy"))
            if input_state is not None and "input_result_state" in artifact:
                self.assertEqual(input_state, artifact.get("input_result_state"))
        self.assertEqual(status, manifest.get("overall_status"))
        included = {entry["path"]: entry["sha256"]
                    for entry in manifest.get("included", [])}
        actual_files = {rel: record for rel, record in case["destination_tree"].items()
                        if record[0] == "file"}
        self.assertEqual(set(included), set(actual_files) - {"evidence-manifest.json"})
        for rel, record in actual_files.items():
            path = os.path.join(dest, *rel.split("/"))
            self.assertEqual(record[1], os.path.getsize(path), rel)
            self.assertEqual(record[2], lv.sha256_file(path), rel)
            if rel in included:
                self.assertEqual(included[rel], record[2], rel)
        assert_tree_no_raw(self, dest, {"current": case["current"]})
        return payload, manifest

    def _assert_real_later(self, case, status, publication=None):
        summary, receipt, disk_hashes = self._assert_later_outputs(
            case["later"], status, {"current": case["current"]}, publication,
            case["stdout"])
        # Record only hashes computed from the independent disk readback, never a
        # hash of the same captured byte string on both sides of an assertion.
        case["independent_later_hashes"] = disk_hashes
        self.assertIn("run_tag=" + str(summary.get("run_tag")), case["stdout"])
        self.assertEqual(summary.get("run_tag"), receipt.get("run_tag"))
        console_hash = hashlib.sha256(case["stdout"].encode("utf-8")).hexdigest()
        case["independent_later_console_sha256"] = console_hash
        proof = ("PROOF later-readback=independent exact-captured-bytes=yes publication=%s "
                 "summary_disk_sha256=%s receipt_disk_sha256=%s console_sha256=%s"
                 % (summary.get("summary_publication"), disk_hashes["summary.json"],
                    disk_hashes["summary-receipt.json"], console_hash))
        if summary.get("summary_publication") == "COMMIT":
            print(proof + " receipt_summary_sha256=verified")
        else:
            print(proof + " durable-later-hash-claim=absent")
        return summary, receipt

    def _assert_output_text_absent(self, case, text, label):
        """Assert external/sentinel text is absent without printing that text."""
        needle = text.encode("utf-8")
        surfaces = [("console", case["stdout"].encode("utf-8"))]
        disk_later = self._capture_later_outputs()
        self.assertEqual(set(case["later"]), set(disk_later))
        for name, data in disk_later.items():
            self.assertEqual(case["later"][name], data,
                             "later output changed before external-content scan: " + name)
            surfaces.append((name, data))
        for current, _dirs, files in os.walk(case["dest"]):
            for name in files:
                path = os.path.join(current, name)
                with open(path, "rb") as handle:
                    surfaces.append((os.path.relpath(path, case["dest"]), handle.read()))
        leaks = [name for name, data in surfaces if needle in data]
        self.assertFalse(leaks, "external content reached outputs: %s %s" % (label, leaks))

    def _assert_clean_no_result_producer(self, observed):
        events = observed["events"]
        names = [event[0] for event in events]
        self.assertIsNone(observed["raised"])
        self.assertIn(("producer-before", False), events)
        after_index = names.index("producer-after")
        scan_index = names.index("result-scan")
        snapshot_index = names.index("snapshot")
        self.assertLess(scan_index, after_index,
                        "producer bytes were not scanned inside the producer boundary")
        self.assertLess(after_index, snapshot_index,
                        "authoritative snapshot did not immediately follow production")
        self.assertLess(snapshot_index, names.index("publish"))
        self.assertLess(names.index("publish"), names.index("later-output"))
        self.assertFalse(events[scan_index][1],
                         "result_json_path was set before a clean producer scan")
        after = events[after_index]
        self.assertTrue(after[1], "producer did not create exactly one source result")
        self.assertTrue(after[2], "clean producer did not record its actual solo path")
        self.assertFalse([c for c in after[3]
                          if c.get("status") == "PASS"
                          and any(word in str(c.get("name")) for word in
                                  ("producer", "forensic", "scenario-input"))],
                         "producer improperly marked its own output PASS")
        snapshot = events[snapshot_index]
        self.assertEqual("solo-result", snapshot[1])
        self.assertEqual(["result.json"], snapshot[2])
        self.assertTrue(os.path.isfile(observed["result_path"]))
        self.assertFalse(os.path.lexists(observed["probe_path"]))
        changed = sorted(set(observed["before"]) | set(observed["produced"]))
        changed = [rel for rel in changed
                   if observed["before"].get(rel) != observed["produced"].get(rel)]
        self.assertEqual(["result.json"], changed)
        self.assertEqual(observed["produced"], observed["after"],
                         "finalization altered producer/source bytes or links")
        self.assertEqual(0, observed["exit_code"])
        payload = json.loads(observed["destination_bytes"].decode("utf-8"))
        self.assertEqual("PASS", payload.get("status"))
        self.assertEqual("solo-result", payload.get("input_result_state"))
        raw = {"current": observed["current"]}
        self._assert_later_outputs(observed["later"], "PASS", raw, "COMMIT",
                                   observed["stdout"])
        assert_no_raw(self, observed["destination_bytes"], raw, "producer destination")

    def test_architecture_actual_focus_main_clean_source_summary_console_and_run_tag(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        summary_path = os.path.join(self.build_live, "summary.json")
        os.makedirs(self.build_live, exist_ok=True)
        with open(summary_path, "w") as handle:
            handle.write('{"run_tag":"old-run-tag","status":"PASS"}\n')
        before = source_snapshot(run_dir)
        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(0, exit_code)
        self.assert_source_unchanged(before)
        self.assert_destination("PASS", raw_by_label={"current": current})
        summary, receipt = self.assert_summary("PASS", {"current": current})
        self.assertNotEqual("old-run-tag", summary.get("run_tag"))
        self.assertNotIn("old-run-tag", stdout.getvalue())
        assert_no_raw(self, stdout.getvalue(), {"current": current}, "focus main console")
        self.assertEqual("COMMIT", receipt.get("summary_publication"))

    def test_architecture_actual_focus_main_previous_only_source_log_fail(self):
        run_dir = self._prepare_main_run(focus=True)
        previous = "RAW-ARCH-MAIN-PREVIOUS-FOCUS"
        current = self.canaries["token"]
        with open(os.path.join(run_dir, "core", "logs", "latest.log"), "a") as handle:
            handle.write(previous + "\n")
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        stdout = io.StringIO()
        with mock.patch.object(lv, "_CANARY_REGISTRY", [{"token": previous}]), \
                self._focus_dependencies(run_dir, current, mock_result), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assert_source_unchanged(before)
        self.assert_destination("FAIL", raw_by_label={"previous": previous, "current": current})
        self.assert_summary("FAIL", {"previous": previous, "current": current})
        assert_no_raw(self, stdout.getvalue(),
                      {"previous": previous, "current": current}, "raw focus main console")

    def test_architecture_actual_normal_main_clean_and_current_result_leak(self):
        for leak in (False, True):
            with self.subTest(leak=leak):
                with tempfile.TemporaryDirectory() as tmp:
                    self.tmp = tmp
                    self.build_live = os.path.join(tmp, "build", "live")
                    self.evidence_runs = os.path.join(tmp, "evidence", "runs")
                    run_dir = self._prepare_main_run(focus=False)
                    current = "RAW-ARCH-MAIN-CURRENT-NORMAL"
                    if leak:
                        with open(os.path.join(run_dir, "result.json"), "a") as handle:
                            handle.write("\n" + current + "\n")
                    before = source_snapshot(run_dir)
                    stdout = io.StringIO()
                    with mock.patch.object(lv, "BUILD_LIVE", self.build_live), \
                            mock.patch.object(lv, "EVIDENCE_RUNS", self.evidence_runs), \
                            mock.patch.object(lv, "REPO_ROOT", tmp), \
                            self._normal_dependencies(run_dir, current), \
                            contextlib.redirect_stdout(stdout):
                        exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                             "--mode", "sync"])
                    expected = "FAIL" if leak else "PASS"
                    self.assertEqual(1 if leak else 0, exit_code)
                    self.assert_source_unchanged(before)
                    self.assert_destination(expected, raw_by_label={"current": current})
                    self.assert_summary(expected, {"current": current})
                    assert_no_raw(self, stdout.getvalue(), {"current": current},
                                  "normal main console")

    def test_architecture_actual_main_initial_writer_fault_recovers_terminal(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        real_write = lv.write_result_json
        calls = []

        def raw_once(path, text):
            calls.append(path)
            evidence_writes = [p for p in calls
                               if os.path.abspath(self.evidence_runs) in os.path.abspath(p)]
            if len(evidence_writes) == 1:
                return real_write(path, text + "\n" + current)
            return real_write(path, text)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "write_result_json", side_effect=raw_once), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assert_source_unchanged(before)
        self.assert_destination("FAIL", raw_by_label={"current": current})
        self.assert_summary("FAIL", {"current": current})
        self.assertTrue(any("terminal" in path for path in calls))
        assert_no_raw(self, stdout.getvalue(), {"current": current}, "recovery console")

    def test_architecture_actual_main_terminal_fault_fixed_output_no_authoritative_pass(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        real_replace = os.replace

        def fail_directories(src, dst):
            if os.path.isdir(src) and os.path.abspath(dst) == os.path.abspath(self.dest):
                raise OSError("injected main terminal fault")
            return real_replace(src, dst)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv.os, "replace", side_effect=fail_directories), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assertFalse(os.path.exists(self.dest))
        self.assert_source_unchanged(before)
        summary, receipt = self.assert_summary("BLOCKED", {"current": current})
        self.assertEqual([], summary.get("rows"))
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("BLOCKED", receipt.get("status"))
        self.assertIn("evidence publication aborted", stdout.getvalue())
        assert_no_raw(self, stdout.getvalue(), {"current": current}, "terminal main console")

    def test_architecture_post_commit_summary_fault_does_not_rewrite_history(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        committed = {}
        real_finalize = lv._finalize_evidence
        real_write = lv.write_result_json

        def capture_commit(*args, **kwargs):
            result = real_finalize(*args, **kwargs)
            with open(os.path.join(self.dest, "result.json"), "rb") as handle:
                committed["result"] = handle.read()
            with open(os.path.join(self.dest, "evidence-manifest.json"), "rb") as handle:
                committed["manifest"] = handle.read()
            return result

        def stale_summary_once(path, text):
            if "summary" in os.path.basename(path) and "summary" not in committed:
                committed["summary"] = True
                return real_write(path, "STALE-SUMMARY")
            return real_write(path, text)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "_finalize_evidence", side_effect=capture_commit), \
                mock.patch.object(lv, "write_result_json", side_effect=stale_summary_once), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assertTrue(committed.get("summary"), "summary fault was not injected")
        with open(os.path.join(self.dest, "result.json"), "rb") as handle:
            self.assertTrue(committed["result"] == handle.read())
        with open(os.path.join(self.dest, "evidence-manifest.json"), "rb") as handle:
            self.assertTrue(committed["manifest"] == handle.read())
        self.assert_source_unchanged(before)
        self.assert_destination("PASS", raw_by_label={"current": current})
        summary, receipt = self.assert_summary("BLOCKED", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertIn("post-commit output fault", stdout.getvalue())
        assert_no_raw(self, stdout.getvalue(), {"current": current}, "post-commit console")

    def test_architecture_unpublished_clean_result_cannot_pass_main(self):
        unpublished = {"row": self.row, "run_id": "unpublished-clean",
                       "status": "PASS", "checks": []}
        stdout = io.StringIO()
        with mock.patch.object(lv, "run_focus_broken", return_value=unpublished), \
                mock.patch.object(lv, "REPO_ROOT", self.tmp), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code,
                         "clean but unpublished result produced process PASS")
        summary, receipt = self.assert_summary("BLOCKED")
        self.assertEqual([], summary.get("rows"))
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertIn("evidence publication aborted", stdout.getvalue())

    def test_architecture_console_io_fault_returns_nonzero_with_fixed_receipt(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        stdout = io.StringIO()
        raised = None
        exit_code = None
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "_emit_console",
                                  side_effect=OSError("injected console I/O fault")), \
                contextlib.redirect_stdout(stdout):
            try:
                exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                     "--focus", "broken", "--mode", "async"])
            except Exception as exc:
                raised = exc
        self.assertIsNone(raised, "console I/O fault escaped as an uncaught exception")
        self.assertEqual(1, exit_code)
        self.assert_source_unchanged(before)
        self.assert_destination("PASS", raw_by_label={"current": current})
        summary, receipt = self.assert_summary("BLOCKED", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("post-commit output fault", receipt.get("error"))
        self.assertEqual([], summary.get("rows"))

    def test_boundary_focus_no_result_producer_and_disabled_control(self):
        control = self._observe_main_producer(focus=True, disable_producer=True)
        self.assertIsNone(control["raised"])
        self.assertEqual(1, control["exit_code"])
        self.assertFalse(os.path.lexists(control["result_path"]))
        self.assertFalse(os.path.lexists(control["probe_path"]))
        self.assertEqual(control["before"], control["after"])
        self.assertEqual(control["produced"], control["after"])
        self.assertIn("producer-disabled", [e[0] for e in control["events"]])
        snapshots = [e for e in control["events"] if e[0] == "snapshot"]
        self.assertTrue(snapshots)
        self.assertEqual("missing", snapshots[0][1])
        payload = json.loads(control["destination_bytes"].decode("utf-8"))
        self.assertEqual("BLOCKED", payload.get("status"))
        self.assertEqual("missing", payload.get("input_result_state"))
        self.assertFalse(os.path.exists(os.path.join(self.dest, "probe-result.json")))
        raw = {"current": control["current"]}
        self._assert_later_outputs(control["later"], "BLOCKED", raw, None,
                                   control["stdout"])
        assert_no_raw(self, control["destination_bytes"], raw, "disabled producer result")

        observed = self._observe_main_producer(focus=True)
        self._assert_clean_no_result_producer(observed)

    def test_boundary_normal_no_result_producer_boundary(self):
        observed = self._observe_main_producer(focus=False)
        self._assert_clean_no_result_producer(observed)

    def test_boundary_raw_producer_fails_before_hint_and_is_rescanned(self):
        observed = self._observe_main_producer(focus=True, raw_producer=True)
        events = observed["events"]
        names = [event[0] for event in events]
        self.assertIsNone(observed["raised"])
        after_index = names.index("producer-after")
        scan_indexes = [i for i, name in enumerate(names) if name == "result-scan"]
        self.assertGreaterEqual(len(scan_indexes), 2,
                                "producer and authoritative snapshot must both rescan bytes")
        first_scan = scan_indexes[0]
        self.assertLess(first_scan, after_index)
        self.assertFalse(events[first_scan][1])
        self.assertTrue(events[first_scan][2])
        after = events[after_index]
        self.assertTrue(after[1])
        self.assertFalse(after[2], "raw producer input received an authoritative hint")
        self.assertFalse([c for c in after[3] if c.get("status") == "PASS"
                          and any(word in str(c.get("name")) for word in
                                  ("producer", "forensic", "scenario-input"))])
        snapshot_index = names.index("snapshot")
        self.assertGreater(snapshot_index, after_index)
        self.assertEqual("solo-result", events[snapshot_index][1])
        self.assertFalse(events[snapshot_index][3])
        self.assertEqual(observed["produced"], observed["after"])
        self.assertEqual(1, observed["exit_code"])
        with open(observed["result_path"], "rb") as handle:
            self.assertTrue(observed["current"].encode("utf-8") in handle.read(),
                            "raw forensic input was not preserved for independent rescan")
        payload = json.loads(observed["destination_bytes"].decode("utf-8"))
        self.assertEqual("FAIL", payload.get("status"))
        self.assertEqual("solo-result", payload.get("input_result_state"))
        raw = {"current": observed["current"]}
        self._assert_later_outputs(observed["later"], "FAIL", raw, None,
                                   observed["stdout"])
        assert_tree_no_raw(self, self.dest, raw)

    def test_boundary_existing_solo_producer_does_not_mutate_hint_or_source(self):
        observed = self._observe_main_producer(focus=True, with_result=True)
        events = observed["events"]
        names = [event[0] for event in events]
        self.assertIsNone(observed["raised"])
        self.assertIn(("producer-before", True), events)
        after = events[names.index("producer-after")]
        self.assertEqual(bool(observed["producer_hint_before"]), after[2])
        self.assertFalse(after[2], "existing solo input was altered with a producer hint")
        self.assertEqual(observed["producer_checks_before"], after[3])
        snapshot = events[names.index("snapshot")]
        self.assertEqual("solo-result", snapshot[1])
        self.assertFalse(snapshot[3], "existing solo state was overridden by a hint")
        self.assertEqual(observed["before"], observed["produced"])
        self.assertEqual(observed["produced"], observed["after"])
        self.assertEqual(0, observed["exit_code"])
        payload = json.loads(observed["destination_bytes"].decode("utf-8"))
        self.assertEqual("PASS", payload.get("status"))
        self.assertEqual("solo-result", payload.get("input_result_state"))
        self._assert_later_outputs(
            observed["later"], "PASS", {"current": observed["current"]}, "COMMIT",
            observed["stdout"])

    def test_boundary_emit_console_refuses_raw_and_sanitized_leaks_before_print(self):
        current = self.canaries["token"]
        for mode in ("raw", "sanitized"):
            with self.subTest(mode=mode):
                stdout = io.StringIO()
                raised = None
                real_redact = lv.redact

                def leak_sanitized(text, canaries):
                    return real_redact(text, canaries) + current

                with contextlib.ExitStack() as stack:
                    if mode == "sanitized":
                        stack.enter_context(mock.patch.object(
                            lv, "redact", side_effect=leak_sanitized))
                    stack.enter_context(contextlib.redirect_stdout(stdout))
                    try:
                        lv._emit_console([current if mode == "raw" else "clean"],
                                         {"token": current})
                    except lv.EvidenceFault as exc:
                        raised = exc
                self.assertIsNotNone(raised,
                                     "detected console representation reached print")
                self.assertEqual("", stdout.getvalue(),
                                 "detected console text was printed")
                assert_no_raw(self, stdout.getvalue(), {"current": current},
                              "direct console emission")

    def test_boundary_sanitized_emission_leak_aborts_later_artifacts(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        committed = {}
        real_finalize = lv._finalize_evidence
        real_emit = lv._emit_console
        real_redact = lv.redact
        emission_count = [0]

        def capture_commit(*args, **kwargs):
            result = real_finalize(*args, **kwargs)
            for name in ("result.json", "evidence-manifest.json"):
                with open(os.path.join(self.dest, name), "rb") as handle:
                    committed[name] = handle.read()
            return result

        def emit_leak_once(lines, canaries):
            emission_count[0] += 1
            if emission_count[0] != 1:
                return real_emit(lines, canaries)
            def leak_once(text, values):
                return real_redact(text, values) + current
            with mock.patch.object(lv, "redact", side_effect=leak_once):
                return real_emit(lines, canaries)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "_finalize_evidence", side_effect=capture_commit), \
                mock.patch.object(lv, "_emit_console", side_effect=emit_leak_once), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        summary, receipt = self.assert_summary("FAIL", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertNotEqual("COMMIT", receipt.get("summary_publication"))
        self.assertTrue("row " not in stdout.getvalue(),
                        "detected pre-abort console representation was printed")
        self.assertIn("post-commit output fault", stdout.getvalue())
        assert_no_raw(self, stdout.getvalue(), {"current": current},
                      "sanitized emission leak console")
        self.assertEqual(before, source_snapshot(run_dir))
        for name, data in committed.items():
            with open(os.path.join(self.dest, name), "rb") as handle:
                self.assertEqual(data, handle.read(), "committed history changed: " + name)

    def test_boundary_capability_console_io_uses_fixed_abort(self):
        stdout = io.StringIO()
        raised = None
        exit_code = None
        with mock.patch.object(lv, "_emit_console",
                               side_effect=OSError("injected capability console fault")), \
                contextlib.redirect_stdout(stdout):
            try:
                exit_code = lv.main(["--row", "1.21.4", "--task", "live1_21_4",
                                     "--focus", "broken"])
            except Exception as exc:
                raised = exc
        self.assertIsNone(raised, "main emission exception escaped fixed abort handling")
        self.assertEqual(1, exit_code)
        summary, receipt = self.assert_summary("BLOCKED")
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))

    def test_boundary_aborted_prior_fail_is_not_downgraded(self):
        result = {"row": self.row, "run_id": "boundary-aborted-prior-fail",
                  "run_dir": self.run_dir, "status": "FAIL",
                  "checks": [{"name": "raw-input", "status": "FAIL", "detail": "raw"}],
                  "process_outcome": {"status": "ABORTED", "fault_status": "BLOCKED",
                                      "detail": "evidence publication aborted"}}
        before = source_snapshot(self.run_dir)
        stdout = io.StringIO()
        with mock.patch.object(lv, "run_focus_broken", return_value=result), \
                mock.patch.object(lv, "REPO_ROOT", self.tmp), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        summary, receipt = self.assert_summary("FAIL")
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("FAIL", result.get("status"))
        self.assertEqual(before, source_snapshot(self.run_dir))
        self.assertIn("evidence publication aborted", stdout.getvalue())

    def test_boundary_initial_raw_fail_terminal_blocked_stays_fail_aborted(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        real_write = lv.write_result_json
        real_replace = lv.os.replace
        calls = []

        def raw_once(path, text):
            calls.append(path)
            evidence_writes = [p for p in calls
                               if os.path.abspath(self.evidence_runs) in os.path.abspath(p)]
            if len(evidence_writes) == 1:
                return real_write(path, text + "\n" + current)
            return real_write(path, text)

        def fail_directories(src, dst):
            if os.path.isdir(src) and os.path.abspath(dst) == os.path.abspath(self.dest):
                raise OSError("injected terminal directory fault")
            return real_replace(src, dst)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "write_result_json", side_effect=raw_once), \
                mock.patch.object(lv.os, "replace", side_effect=fail_directories), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assertFalse(os.path.exists(self.dest))
        self.assertEqual(before, source_snapshot(run_dir))
        summary, receipt = self.assert_summary("FAIL", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("FAIL", receipt.get("status"))
        self.assertIn("evidence publication aborted", stdout.getvalue())
        assert_no_raw(self, stdout.getvalue(), {"current": current},
                      "initial raw terminal console")

    def test_boundary_committed_fail_stale_later_blocked_preserves_history(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        with open(os.path.join(run_dir, "result.json"), "a") as handle:
            handle.write("\n" + current + "\n")
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        committed = {}
        real_finalize = lv._finalize_evidence
        real_write = lv.write_result_json

        def capture_commit(*args, **kwargs):
            result = real_finalize(*args, **kwargs)
            for name in ("result.json", "evidence-manifest.json"):
                with open(os.path.join(self.dest, name), "rb") as handle:
                    committed[name] = handle.read()
            return result

        def stale_summary_once(path, text):
            if "summary" in os.path.basename(path) and "summary" not in committed:
                committed["summary"] = True
                return real_write(path, "STALE-SUMMARY")
            return real_write(path, text)

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "_finalize_evidence", side_effect=capture_commit), \
                mock.patch.object(lv, "write_result_json", side_effect=stale_summary_once), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        self.assertTrue(committed.get("summary"))
        summary, receipt = self.assert_summary("FAIL", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("FAIL", receipt.get("status"))
        self.assert_destination("FAIL", raw_by_label={"current": current})
        self.assertEqual(before, source_snapshot(run_dir))
        for name in ("result.json", "evidence-manifest.json"):
            with open(os.path.join(self.dest, name), "rb") as handle:
                self.assertEqual(committed[name], handle.read())
        assert_no_raw(self, stdout.getvalue(), {"current": current},
                      "committed fail stale later console")

    def test_boundary_committed_fail_console_io_preserves_fail_and_history(self):
        run_dir = self._prepare_main_run(focus=True)
        current = self.canaries["token"]
        with open(os.path.join(run_dir, "result.json"), "a") as handle:
            handle.write("\n" + current + "\n")
        mock_result = {"ok": False, "errors": [
            {"path": "broken.sk", "line": 6, "severity": "error", "message": "parse"}],
            "warnings": [], "scripts": [{"path": "broken.sk", "status": "failed"}]}
        before = source_snapshot(run_dir)
        committed = {}
        real_finalize = lv._finalize_evidence

        def capture_commit(*args, **kwargs):
            result = real_finalize(*args, **kwargs)
            for name in ("result.json", "evidence-manifest.json"):
                with open(os.path.join(self.dest, name), "rb") as handle:
                    committed[name] = handle.read()
            return result

        stdout = io.StringIO()
        with self._focus_dependencies(run_dir, current, mock_result), \
                mock.patch.object(lv, "_finalize_evidence", side_effect=capture_commit), \
                mock.patch.object(lv, "_emit_console",
                                  side_effect=OSError("injected prior-fail console fault")), \
                contextlib.redirect_stdout(stdout):
            exit_code = lv.main(["--row", self.row, "--task", "live1_21",
                                 "--focus", "broken", "--mode", "async"])
        self.assertEqual(1, exit_code)
        summary, receipt = self.assert_summary("FAIL", {"current": current})
        self.assertEqual("ABORTED", summary.get("summary_publication"))
        self.assertEqual("ABORTED", receipt.get("summary_publication"))
        self.assertEqual("FAIL", receipt.get("status"))
        self.assertEqual(before, source_snapshot(run_dir))
        for name in ("result.json", "evidence-manifest.json"):
            with open(os.path.join(self.dest, name), "rb") as handle:
                self.assertEqual(committed[name], handle.read())
        assert_no_raw(self, stdout.getvalue(), {"current": current},
                      "committed fail console I/O")

    def test_proof_real_freshness_focus_and_normal_actual_main(self):
        for focus in (True, False):
            with self.subTest(focus=focus):
                case = self._real_main_observer(focus=focus)
                self.assertIsNone(case["raised"])
                self.assertEqual(0, case["exit_code"])
                self.assertEqual({"@root": ("missing",)}, case["before"])
                events = case["events"]
                names = [event[0] for event in events]
                self.assertIn(("stage-before", True, False), events)
                self.assertIn(("stage-after", True), events)
                self.assertIn(("producer-before", False, case["run_dir"]), events)
                after_index = names.index("producer-after")
                self.assertTrue(events[after_index][1])
                self.assertTrue(events[after_index][2])
                self.assertEqual("PASS", events[after_index][3])
                snapshot_index = names.index("snapshot")
                self.assertEqual("solo-result", events[snapshot_index][1])
                self.assertEqual(["result.json"], events[snapshot_index][2])
                self.assertTrue(events[snapshot_index][3])
                self.assertLess(names.index("producer-before"), after_index)
                self.assertLess(after_index, snapshot_index)
                self.assertLess(snapshot_index, names.index("publish"))
                self.assertLess(names.index("publish"), names.index("later-output"))
                self.assertLess(names.index("later-output"), names.index("console"))
                self.assertTrue(os.path.isfile(case["result_path"]))
                self.assertFalse(os.path.lexists(case["probe_path"]))
                self.assertEqual(case["produced"], case["after"],
                                 "real-fresh finalization changed source bytes/links")
                self.assertEqual(case["external_before"], case["external_after"])
                self._assert_real_destination(case, "PASS", "solo-result")
                self._assert_real_later(case, "PASS", "COMMIT")
                self.assertIn("process status=PASS", case["stdout"])

    def _assert_freshness_rejection_then_empty_noop_handoff(self, case):
        """Freshness rejects before staging/write; finally handoff still invokes producer."""
        self.assertIsNone(case["raised"])
        self.assertEqual(1, case["exit_code"])
        result = case["result"]
        self.assertIsNotNone(result)
        self.assertFalse(result.get("run_dir"))
        reason = result.get("blocked_reason") or ""
        self.assertIn("must be previously nonexistent (freshness)", reason)
        pipeline = [c for c in result.get("checks", []) if c.get("name") == "pipeline"]
        self.assertTrue(any(c.get("status") == "BLOCKED"
                            and "freshness" in c.get("detail", "") for c in pipeline))

        events = case["events"]
        names = [event[0] for event in events]
        self.assertNotIn("stage-before", names)
        self.assertNotIn("stage-after", names)
        self.assertIn(("handoff-before", "", "BLOCKED"), events)
        self.assertIn(("producer-before", False, ""), events)
        self.assertIn(("producer-open-attempts", 0), events)
        self.assertIn(("producer-after", False, False, "BLOCKED"), events)
        self.assertIn(("handoff-after", "", "BLOCKED"), events)
        self.assertLess(names.index("handoff-before"), names.index("producer-before"))
        self.assertLess(names.index("producer-before"), names.index("producer-open-attempts"))
        self.assertLess(names.index("producer-open-attempts"), names.index("producer-after"))
        self.assertLess(names.index("producer-after"), names.index("handoff-after"))
        self.assertEqual(0, case["producer_open_attempts"],
                         "empty-run-dir producer attempted a file open/write")
        self.assertIsNone(case["producer_return_status"])
        self.assertIsNone(case["producer_hint_before"])
        self.assertIsNone(case["producer_hint_after"])
        self.assertEqual(case["producer_checks_before"], case["producer_checks_after"])
        self.assertFalse(os.path.lexists(case["result_path"]))
        self.assertFalse(os.path.lexists(case["probe_path"]))
        self.assertEqual(case["before"], case["producer_source_before"])
        self.assertEqual(case["producer_source_before"], case["produced"])
        self.assertEqual(case["produced"], case["after"])
        self.assertEqual(case["external_before"], case["external_after"])
        return result

    def test_proof_real_freshness_reused_run_rejects_before_staging_and_producer_write_then_noop_handoff(self):
        sentinel = "REUSED-EXTERNAL-SENTINEL"

        def setup(case):
            with open(os.path.join(case["run_dir"], "sentinel.txt"), "w") as handle:
                handle.write("preexisting source sentinel\n")
            external = os.path.join(self.tmp, "reused-external.txt")
            with open(external, "w") as handle:
                handle.write(sentinel)
            case["external_roots"].append(external)

        case = self._real_main_observer(focus=True, setup=setup, precreate=True)
        self._assert_freshness_rejection_then_empty_noop_handoff(case)
        self._assert_output_text_absent(case, sentinel, "reused-run")
        self._assert_real_destination(case, "BLOCKED", "missing")
        self._assert_real_later(case, "BLOCKED", "COMMIT")
        print("PROOF reused-run-sequence=freshness-before-staging-and-producer-write+empty-run-dir-noop-handoff")

    def _assert_link_refusal(self, case, sentinel, input_state, layer,
                             result_link=False, producer_return=None):
        self.assertIsNone(case["raised"])
        self.assertEqual(1, case["exit_code"])
        self.assertIsNone(case["producer_hint_after"])
        self.assertEqual(producer_return, case["producer_return_status"])
        self.assertEqual("BLOCKED", case["result"].get("status"))
        if result_link:
            self.assertTrue(os.path.islink(case["result_path"]))
        else:
            self.assertFalse(os.path.lexists(case["result_path"]))
        self.assertFalse(os.path.lexists(case["probe_path"]))
        self.assertEqual(case["producer_source_before"], case["produced"])
        self.assertEqual(case["produced"], case["after"])
        self.assertEqual(case["external_before"], case["external_after"])
        self._assert_real_destination(case, "BLOCKED", input_state)
        self._assert_real_later(case, "BLOCKED")
        self._assert_output_text_absent(case, sentinel, layer)
        print("PROOF link-layer=" + layer)

    def test_proof_no_result_root_link_freshness_rejects_before_staging_and_producer_write_then_noop_handoff(self):
        sentinel = "ROOT-LINK-EXTERNAL-SENTINEL"

        def setup(case):
            external = os.path.join(self.tmp, "root-link-external")
            os.makedirs(external)
            with open(os.path.join(external, "sentinel.txt"), "w") as handle:
                handle.write(sentinel)
            case["external_roots"].append(external)
            os.symlink(external, case["run_dir"], target_is_directory=True)

        case = self._real_main_observer(focus=True, setup=setup)
        self._assert_freshness_rejection_then_empty_noop_handoff(case)
        self._assert_link_refusal(
            case, sentinel, "missing",
            "real-freshness-root-link-before-staging-and-producer-write+empty-noop-handoff")

    def test_proof_no_result_descendant_file_link_producer_refusal(self):
        sentinel = "FILE-LINK-EXTERNAL-SENTINEL"

        def setup(case):
            external = os.path.join(self.tmp, "file-link-external.txt")
            with open(external, "w") as handle:
                handle.write(sentinel)
            case["external_roots"].append(external)
            case["external_file"] = external

        def stage_observer(case, core_dir, staged):
            os.symlink(case["external_file"], os.path.join(core_dir, "logs", "linked.log"))

        case = self._real_main_observer(focus=True, setup=setup,
                                        stage_observer=stage_observer)
        names = [event[0] for event in case["events"]]
        self.assertIn(("stage-before", True, False), case["events"])
        self.assertIn(("producer-before", False, case["run_dir"]), case["events"])
        snapshot = case["events"][names.index("snapshot")]
        self.assertEqual("unavailable", snapshot[1])
        self._assert_link_refusal(case, sentinel, "unavailable",
                                  "producer-descendant-file-link",
                                  producer_return="BLOCKED")

    def test_proof_no_result_descendant_directory_link_producer_refusal(self):
        sentinel = "DIRECTORY-LINK-EXTERNAL-SENTINEL"

        def setup(case):
            external = os.path.join(self.tmp, "directory-link-external")
            os.makedirs(external)
            with open(os.path.join(external, "nested.txt"), "w") as handle:
                handle.write(sentinel)
            case["external_roots"].append(external)
            case["external_directory"] = external

        def stage_observer(case, core_dir, staged):
            os.symlink(case["external_directory"],
                       os.path.join(core_dir, "plugins", "Skript", "scripts", "linked-dir"),
                       target_is_directory=True)

        case = self._real_main_observer(focus=True, setup=setup,
                                        stage_observer=stage_observer)
        names = [event[0] for event in case["events"]]
        self.assertIn(("stage-before", True, False), case["events"])
        snapshot = case["events"][names.index("snapshot")]
        self.assertEqual("unavailable", snapshot[1])
        self._assert_link_refusal(case, sentinel, "unavailable",
                                  "producer-descendant-directory-link",
                                  producer_return="BLOCKED")

    def test_proof_preexisting_result_link_noop_then_snapshot_refusal(self):
        sentinel = "RESULT-LINK-EXTERNAL-SENTINEL"

        def setup(case):
            external = os.path.join(self.tmp, "result-link-external.json")
            with open(external, "w") as handle:
                handle.write('{"status":"PASS","external":"' + sentinel + '"}\n')
            case["external_roots"].append(external)
            case["external_result"] = external

        def stage_observer(case, _core_dir, staged):
            os.symlink(case["external_result"], case["result_path"])

        case = self._real_main_observer(focus=True, setup=setup,
                                        stage_observer=stage_observer)
        names = [event[0] for event in case["events"]]
        after = case["events"][names.index("producer-after")]
        self.assertTrue(after[1])
        self.assertFalse(after[2])
        self.assertEqual(case["producer_checks_before"], case["producer_checks_after"])
        snapshot = case["events"][names.index("snapshot")]
        self.assertEqual("unavailable", snapshot[1])
        self.assertFalse(snapshot[3])
        self._assert_link_refusal(case, sentinel, "unavailable",
                                  "producer-existing-noop+snapshot-result-link",
                                  result_link=True)

    def _assert_producer_fault_artifacts(self, case, fault_event, input_state,
                                         status="BLOCKED"):
        self.assertIsNone(case["raised"])
        self.assertEqual(1, case["exit_code"])
        self.assertIsNone(case["producer_hint_after"])
        self.assertEqual("BLOCKED", case["producer_return_status"])
        self.assertEqual(status, case["result"].get("status"))
        self._assert_producer_fault_order(case, fault_event)
        self.assertEqual(case["produced"], case["after"])
        self.assertEqual(case["external_before"], case["external_after"])
        payload, _manifest = self._assert_real_destination(case, status, input_state)
        self._assert_real_later(case, status)
        return payload

    def test_proof_producer_write_fault_cleans_same_inode_actual_main(self):
        case = self._real_main_observer(
            focus=True, producer_observer=self._producer_fault_observer("write"))
        self._assert_producer_fault_artifacts(case, "producer-write-fault", "missing")
        self.assertFalse(os.path.lexists(case["result_path"]))
        identities = case["fault_identities"]
        self.assertEqual(identities["created"], identities["removed"])
        self.assertIn("producer-cleanup-remove", [e[0] for e in case["events"]])
        self.assertEqual(case["producer_source_before"], case["produced"])

    def test_proof_producer_readback_mismatch_cleans_same_inode_actual_main(self):
        case = self._real_main_observer(
            focus=True, producer_observer=self._producer_fault_observer("readback"))
        self._assert_producer_fault_artifacts(
            case, "producer-readback-mismatch", "missing")
        self.assertFalse(os.path.lexists(case["result_path"]))
        identities = case["fault_identities"]
        self.assertEqual(identities["created"], identities["removed"])
        self.assertIn("producer-cleanup-remove", [e[0] for e in case["events"]])
        self.assertEqual(case["producer_source_before"], case["produced"])

    def test_proof_producer_replacement_survives_cleanup_actual_main(self):
        case = self._real_main_observer(
            focus=True, producer_observer=self._producer_fault_observer("replace"))
        self._assert_producer_fault_artifacts(case, "producer-replaced", "solo-result")
        self.assertTrue(os.path.isfile(case["result_path"]))
        with open(case["result_path"], "rb") as handle:
            self.assertEqual(case["replacement_bytes"], handle.read())
        self.assertEqual(case["replacement_hash"], lv.sha256_file(case["result_path"]))
        identities = case["fault_identities"]
        self.assertNotEqual(identities["created"], identities["replacement"])
        self.assertEqual(identities["replacement"],
                         (os.lstat(case["result_path"]).st_dev,
                          os.lstat(case["result_path"]).st_ino))
        self.assertNotIn("producer-cleanup-remove", [e[0] for e in case["events"]])

    def test_proof_producer_cleanup_failure_persists_blocked_actual_main(self):
        case = self._real_main_observer(
            focus=True, producer_observer=self._producer_fault_observer("cleanup"))
        payload = self._assert_producer_fault_artifacts(
            case, "producer-write-fault", "solo-result")
        self.assertTrue(os.path.isfile(case["result_path"]))
        names = [event[0] for event in case["events"]]
        self.assertIn("producer-cleanup-fault", names)
        self.assertLess(names.index("producer-write-fault"),
                        names.index("producer-cleanup-fault"))
        checks = [c for c in payload.get("checks", []) if c.get("name") == "scenario-input"]
        self.assertTrue(checks)
        self.assertEqual("BLOCKED", checks[0].get("status"))
        self.assertIn("cleanup failed", checks[0].get("detail", ""))
        self.assertEqual(case["fault_identities"]["created"],
                         (os.lstat(case["result_path"]).st_dev,
                          os.lstat(case["result_path"]).st_ino))
        print("PROOF cleanup-leftover-sha256=" + lv.sha256_file(case["result_path"]))

    def test_proof_prior_fail_plus_cleanup_blocked_remains_fail_actual_main(self):
        def setup(case):
            case["mock_result"]["errors"][0]["line"] = 5

        case = self._real_main_observer(
            focus=True, setup=setup,
            producer_observer=self._producer_fault_observer("cleanup_prior_fail"))
        payload = self._assert_producer_fault_artifacts(
            case, "producer-write-fault", "solo-result", status="FAIL")
        self.assertEqual("FAIL", case["producer_status_after"])
        checks = [c for c in payload.get("checks", []) if c.get("name") == "scenario-input"]
        self.assertTrue(checks)
        self.assertEqual("BLOCKED", checks[0].get("status"))
        self.assertIn("cleanup failed", checks[0].get("detail", ""))
        self.assertTrue(os.path.isfile(case["result_path"]))


if __name__ == "__main__":
    unittest.main()
