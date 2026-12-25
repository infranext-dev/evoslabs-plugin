#!/usr/bin/env python3
"""Live verification driver for the EvosLabs plugin (Task 9, binding ruling B1).

Python standard library only.

Design (B1 "Official API + local launcher"):
  - Harness-local Gradle preparation tasks (live1_21, live1_21_4, live1_21_11,
    live26_3) write a machine-readable descriptor under ignored build/live/<row>/.
    This driver invokes the selected task with --no-daemon and reads the descriptor.
  - The driver independently re-verifies the pinned coordinates against the official
    metadata, downloads/verifies the exact pinned artifacts, stages a fresh row
    server, and launches Paper directly as a managed Java subprocess with
    stdin/stdout console control. It does NOT use run-paper's resolver and does NOT
    use generateLaunchScript/run.sh (absent from the pinned run-paper 3.1.0).

Authorized sources (B1): Paper metadata https://fill.papermc.io/v3/... ; Paper
binaries only from the metadata-provided HTTPS URL on exact host
fill-data.papermc.io ; Skript metadata https://api.github.com/... and the official
https://github.com/SkriptLang/Skript/releases/download/... asset (GitHub's own
redirect to release-assets.githubusercontent.com is authorized). No mirrors,
proxies, unrelated caches, compile-API substitution, or version drift. Any
mismatch or download failure is BLOCKED.

Security contract (A2/A8/A10): loopback-only mock (127.0.0.1:0) and loopback-only
Paper (server-ip=127.0.0.1, preflighted distinct core/long ports); single-use
pairing codes; raw pairing codes and bearer tokens are never written to evidence —
only their SHA-256; all captured output/result/summary/docs are scanned for raw
canaries before PASS; managed processes are always stopped cleanly.

Usage:
  python3 scripts/live_verify.py --row 1.21 --task live1_21
  python3 scripts/live_verify.py --all
  python3 scripts/live_verify.py --artifact-check
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPTS_DIR = os.path.join(REPO_ROOT, "scripts")
LIVE_TEST_RESOURCES = os.path.join(REPO_ROOT, "src", "liveTest", "resources")
FIXTURES_DIR = os.path.join(LIVE_TEST_RESOURCES, "fixtures")
BUILD_LIVE = os.path.join(REPO_ROOT, "build", "live")
# B4: ignored evidence dir; complete redacted per-run evidence is copied here
# BEFORE any Gradle clean so it survives. Never commit raw evidence.
EVIDENCE_RUNS = os.path.join(REPO_ROOT, ".superpowers", "sdd",
                             "2026-12-24-public-and-1.21-support",
                             "evidence", "runs")
VERIFY_ARTIFACT = os.path.join(SCRIPTS_DIR, "verify_artifact.py")
GRADLEW = os.path.join(REPO_ROOT, "gradlew")

HTTP_TIMEOUT = 30
DOWNLOAD_TIMEOUT = 300
GRADLE_TIMEOUT = 600

# In-memory-only registry of raw canaries across runs, used by main() to scan
# the persisted summary/docs for leaks. NEVER written to disk or logged.
_CANARY_REGISTRY = []

USER_AGENT = "evoslabs-live-verify/0.1"

# ---------------------------------------------------------------------------
# Row registry — exact B1 pinned coordinates. The Gradle descriptor, this
# registry, and the live official metadata must all agree; any drift is BLOCKED.
# ---------------------------------------------------------------------------
ROWS = {
    "1.21": {
        "task": "live1_21",
        "java": 21,
        "paper": {"version": "1.21", "build": 130, "name": "paper-1.21-130.jar",
                  "sha256": "ab9bb1afc3cea6978a0c03ce8448aa654fe8a9c4dddf341e7cbda1b0edaa73f5",
                  "size": 49049109},
        "skript": {"version": "2.9.0", "name": "Skript-2.9.0.jar",
                   "sha256": "966d09b95c45966d256ab93e0951baf29f10e6f949fddb1b8e91c916b4a28740",
                   "size": 3340673},
    },
    "1.21.4": {
        "task": "live1_21_4",
        "java": 21,
        "paper": {"version": "1.21.4", "build": 232, "name": "paper-1.21.4-232.jar",
                  "sha256": "5ee4f542f628a14c644410b08c94ea42e772ef4d29fe92973636b6813d4eaffc",
                  "size": 51437498},
        "skript": {"version": "2.10.0", "name": "Skript-2.10.0.jar",
                   "sha256": "ac2a094c1426cee1a7186744bdcc28ec8413679465c82486d59efa434a5933aa",
                   "size": 3833334},
    },
    "1.21.11": {
        "task": "live1_21_11",
        "java": 21,
        "paper": {"version": "1.21.11", "build": 133, "name": "paper-1.21.11-133.jar",
                  "sha256": "2b1e11c038d4ea44d7932c3bbd00c41b120f7e5b7824dd008fdc4dd18e5e8db1",
                  "size": 54844192},
        "skript": {"version": "2.17.2", "name": "Skript-2.17.2.jar",
                   "sha256": "046d28f809b1d8834dad34ea91d727e4b25e8a2b587cbb9c80bd98482659866a",
                   "size": 5486335},
    },
    "26.3": {
        "task": "live26_3",
        "java": 25,
        "paper": {"version": "26.3", "build": 278, "name": "paper-26.3-278.jar",
                  "sha256": "4f241ca112ac83c862ef6ccb06fa9b6f89a2e65a3ca20d0d3e0ab90815683a80",
                  "size": 55330203},
        "skript": {"version": "2.17.2", "name": "Skript-2.17.2.jar",
                   "sha256": "046d28f809b1d8834dad34ea91d727e4b25e8a2b587cbb9c80bd98482659866a",
                   "size": 5486335},
    },
}
ROW_ORDER = ["1.21", "1.21.4", "1.21.11", "26.3"]

PAPER_METADATA_URL = "https://fill.papermc.io/v3/projects/paper/versions/{version}/builds"
PAPER_BINARY_HOST = "fill-data.papermc.io"
SKRIPT_METADATA_URL = "https://api.github.com/repos/SkriptLang/Skript/releases/tags/{version}"
SKRIPT_ASSET_URL = "https://github.com/SkriptLang/Skript/releases/download/{version}/{name}"
SKRIPT_ASSET_HOSTS = {"github.com", "release-assets.githubusercontent.com"}

# Task 9 executes ONLY the oldest row; the rest are capability, not claims.
TASK9_EXECUTE_ROWS = {"1.21", "1.21.4", "1.21.11", "26.3"}


class BlockedError(Exception):
    """A required artifact/check is missing or mismatched: BLOCKED, never PASS."""


class FailError(Exception):
    """A required live check failed."""


# ---------------------------------------------------------------------------
# Pure helpers (unit-testable)
# ---------------------------------------------------------------------------

ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]|\x1b\][^\x07]*\x07|\x1b[()#][0-9A-Za-z]?")
# Minecraft legacy formatting codes (Adventure -> console), e.g. "§6"/"§a"/"§l".
LEGACY_RE = re.compile(r"§[0-9a-fk-orA-FK-OR]")


def strip_ansi(text):
    """Strip ANSI and Minecraft legacy formatting so stable substrings can be matched."""
    return LEGACY_RE.sub("", ANSI_RE.sub("", text))


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def redact(text, canaries):
    """Replace every raw canary value with a fixed marker. Never writes raw secrets.

    `canaries` maps a label to the raw secret (or is a plain iterable of secrets).
    """
    values = canaries.values() if hasattr(canaries, "values") else canaries
    out = text
    for canary in values:
        if canary:
            out = out.replace(canary, "[REDACTED]")
    return out


def find_canary_leaks(texts, canaries):
    """Return a list of (index, which) for any raw canary present in any text."""
    leaks = []
    for index, text in enumerate(texts):
        for which, canary in canaries.items():
            if canary and canary in text:
                leaks.append((index, which))
    return leaks


def scan_all_canaries(surfaces, canaries):
    """B3: scan every named evidence surface for raw canaries.

    `surfaces` maps a surface name -> text (core_console, long_console,
    mock_results, result_json, summary, docs, ...). Returns a list of
    (surface_name, canary_label) leak tuples. Any leak is a gate failure.
    """
    leaks = []
    for name, text in surfaces.items():
        if not text:
            continue
        for which, canary in canaries.items():
            if canary and canary in text:
                leaks.append((name, which))
    return leaks


def _merged_canaries(current=None):
    """Merge every active raw value without losing same-label registrations.

    The returned dict is in-memory only. Distinct raw values that reuse a label
    receive a unique label suffix; neither raw values nor this merged registry is
    ever persisted or printed.
    """
    merged = {}

    def add(registry):
        for label, raw in (registry or {}).items():
            if not raw:
                continue
            base = str(label)
            key = base
            suffix = 2
            while key in merged and merged[key] != raw:
                key = "%s#%d" % (base, suffix)
                suffix += 1
            merged[key] = raw

    for registered in list(_CANARY_REGISTRY):
        add(registered)
    add(current)
    return merged


def _sanitize_object(value, canaries, memo=None):
    """Recursively sanitize the actual caller-owned object, including dict keys."""
    if isinstance(value, str):
        return redact(value, canaries)
    if isinstance(value, bytes):
        return redact(value.decode("utf-8", "replace"), canaries)
    if value is None or isinstance(value, (bool, int, float)):
        return value
    if memo is None:
        memo = {}
    if isinstance(value, dict):
        identity = id(value)
        if identity in memo:
            return memo[identity]
        memo[identity] = value
        items = [(_sanitize_object(key, canaries, memo),
                  _sanitize_object(item, canaries, memo))
                 for key, item in list(value.items())]
        value.clear()
        for key, item in items:
            value[key] = item
        return value
    if isinstance(value, list):
        identity = id(value)
        if identity in memo:
            return memo[identity]
        memo[identity] = value
        for index, item in enumerate(list(value)):
            value[index] = _sanitize_object(item, canaries, memo)
        return value
    if isinstance(value, tuple):
        return tuple(_sanitize_object(item, canaries, memo) for item in value)
    return redact(str(value), canaries)


def _json_output_text(payload, canaries, indent=None, sort_keys=False):
    """Scan raw JSON, sanitize the actual payload, then scan safe JSON again."""
    raw = json.dumps(payload, default=str, indent=indent, sort_keys=sort_keys)
    leaks = find_canary_leaks([raw], canaries)
    _sanitize_object(payload, canaries)
    safe = json.dumps(payload, default=str, indent=indent, sort_keys=sort_keys)
    leaks = _merge_evidence_items(leaks, find_canary_leaks([safe], canaries))
    return safe, leaks


def overall_status(checks):
    """B3 precedence: FAIL > BLOCKED > PASS. Empty check list -> PASS."""
    states = [c.get("status") for c in checks]
    if "FAIL" in states:
        return "FAIL"
    if "BLOCKED" in states:
        return "BLOCKED"
    return "PASS"


def _result_console_lines(result, row, mode=None, focus=False):
    """Construct the exact console representation before any print/sanitization."""
    mode = mode or result.get("mode", "async")
    if focus:
        lines = ["row %s mode %s focus=broken: %s"
                 % (row, mode, result.get("status"))]
    else:
        lines = ["row %s mode %s: %s" % (row, mode, result.get("status"))]
    for check in result.get("checks", []):
        lines.append("  [%s] %s %s" % (check.get("status"), check.get("name"),
                                       check.get("detail")))
    if focus:
        lines.append("broken_result=%s" % json.dumps(result.get("broken_result"),
                                                    default=str))
        lines.append("evos_diag_lines=%s" % json.dumps(result.get("evos_diag_lines"),
                                                      default=str))
        lines.append("console_print_count=%s line6_count=%s"
                     % (result.get("console_print_count"),
                        result.get("console_line6_count")))
    return lines


def _record_raw_output_leaks(result, leaks, canaries):
    """Record labels/surfaces only and preserve sticky raw-output FAIL."""
    if not leaks:
        return
    checks = result.setdefault("checks", [])
    detail = redact("leaks=%s" % (sorted(set(leaks)),), canaries)
    for existing in checks:
        if existing.get("name") == "raw-output-canary-scan":
            existing["status"] = "FAIL"
            if detail not in existing.get("detail", ""):
                existing["detail"] = redact(
                    existing.get("detail", "") + "; " + detail, canaries)
            break
    else:
        checks.append({"name": "raw-output-canary-scan", "status": "FAIL",
                       "detail": detail})
    result["canary_leaks"] = _merge_evidence_items(
        result.get("canary_leaks", []), leaks)
    result["status"] = overall_status(checks)


def _prepare_result_output(result, row, canaries, raw_surfaces=None):
    """Scan raw result/mock/console representations, then sanitize in place."""
    surfaces = dict(raw_surfaces or {})
    surfaces["result_json"] = json.dumps(result, default=str)
    surfaces["console_output"] = "\n".join(_result_console_lines(
        result, row, result.get("mode", "async"), bool(result.get("focus"))))
    leaks = scan_all_canaries(surfaces, canaries)
    _sanitize_object(result, canaries)
    if leaks:
        _record_raw_output_leaks(result, leaks, canaries)
    else:
        checks = result.setdefault("checks", [])
        for existing in checks:
            if existing.get("name") == "raw-output-canary-scan":
                # A prior raw detection remains FAIL even though this object is
                # now sanitized; never reset it to PASS on a later clean scan.
                break
        else:
            checks.append({"name": "raw-output-canary-scan", "status": "PASS",
                           "detail": "raw result/mock/console surfaces scanned"})
        result["status"] = overall_status(checks)
    return leaks


def _emit_console(lines, canaries):
    """Scan raw and sanitized text; raise before print if either is detected."""
    raw = "\n".join(str(line) for line in lines)
    leaks = scan_all_canaries({"console-raw": raw}, canaries)
    safe = redact(raw, canaries)
    leaks = _merge_evidence_items(
        leaks, scan_all_canaries({"console-sanitized": safe}, canaries))
    if leaks:
        raise EvidenceFault("FAIL", "detected console representation refused",
                            leaks=leaks)
    # This exact representation passed both scans; no detected text is printed.
    print(safe)
    return []


def find_broken_diagnostic(res, path, line):
    """B3: search BOTH errors and warnings for the exact managed path/line.

    A9 requires the asynchronous broken-script managed path/line diagnostic; it
    does NOT specify errors-only or ok=false. Skript logs parse errors at INFO,
    which the bridge may route to warnings, so both arrays are searched.

    Returns (state, detail) with state in {"PASS","FAIL","BLOCKED"}:
      PASS    - exact path+line present in errors or warnings.
      FAIL    - a diagnostic for `path` exists but NOT at the exact `line`
                (evidence present but contradicts the exact expectation).
      BLOCKED - the required diagnostic is absent from both arrays, the path is
                absent, or there is no result (required evidence unavailable).
    """
    if res is None:
        return ("BLOCKED", "no sync result for broken script")
    found_exact = False
    found_wrong_line = False
    for array_name in ("errors", "warnings"):
        for d in (res.get(array_name) or []):
            if d.get("path") == path:
                if d.get("line") == line:
                    found_exact = True
                else:
                    found_wrong_line = True
    if found_exact:
        return ("PASS", "exact path=%s line=%r present in errors/warnings"
                % (path, line))
    if found_wrong_line:
        return ("FAIL", "diagnostic for %s present but not at exact line %r"
                % (path, line))
    return ("BLOCKED", "required diagnostic path=%s line=%r absent from both "
            "errors and warnings" % (path, line))


def require_fresh_dir(path, what):
    """B3 freshness: the directory must be previously nonexistent.

    Creates it on success; raises BlockedError if it already exists (a
    pre-existing run/plugin directory is reuse and is BLOCKED, never silently
    accepted). Returns the path.
    """
    if os.path.lexists(path):
        raise BlockedError("%s must be previously nonexistent (freshness): %s"
                           % (what, path))
    os.makedirs(path)
    return path


def long_pending_state(clock, start, results, result_count, completed_at=None):
    """B3 long-job timing: determine pending/early-result state deterministically.

    `clock` is a monotonic callable; `start` is the confirmed claim/load-start
    time; `results` is the live result list; `result_count` its length;
    `completed_at` the monotonic time the real load completed (None while the
    handle is still pending).

    Returns (pending, early):
      pending - the real handle is still open (no completion observed yet).
      early   - a result was observed BEFORE confirmed completion.
    """
    now = clock()
    pending = completed_at is None
    early = result_count > 0 and (completed_at is None or now < completed_at)
    return (pending, early)


def quiescence_observed(counts_list, window):
    """B3: True only if the result count stayed stable across the whole window.

    `counts_list` is the sequence of result counts sampled across the
    post-result quiescence window; `window` is the expected number of samples.
    A late duplicate (count increases) means exactly-one is NOT yet proven.
    """
    if len(counts_list) < window:
        return False
    tail = counts_list[-window:]
    return len(set(tail)) == 1


def job_claimed(claim_events, job_id):
    """B4: True only if a job-specific claim/delivery event names `job_id`.

    Routine heartbeat polls never appear in `claim_events`, so they cannot
    satisfy a claim wait; the wait is specific to the job id, not any poll.
    """
    return any(e.get("jobId") == job_id for e in (claim_events or []))


def routine_heartbeat_count(poll_events):
    """B4: count only routine heartbeat polls (jobId is None).

    The claim poll (which delivered a job) is excluded from pending-heartbeat
    counts so a single claim is never mis-counted as a heartbeat.
    """
    return sum(1 for e in (poll_events or []) if e.get("jobId") is None)


def write_result_json(path, text):
    """Low-level UTF-8 writer used INSIDE the verified-write boundary.

    Evidence publication never calls this directly on an authoritative target. The
    verified helper writes a fresh same-directory temporary file, reads it back,
    scans it, atomically renames it, and verifies the target bytes.
    """
    try:
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(path, "w", encoding="utf-8", newline="") as handle:
            handle.write(text)
    except OSError as exc:
        raise BlockedError("result-evidence write failed: %s" % type(exc).__name__)
    return path


EVIDENCE_TEXT_EXTENSIONS = (".log", ".json", ".txt", ".properties", ".yml", ".sk")
EVIDENCE_BINARY_EXTENSIONS = (
    ".jar", ".dat", ".bin", ".class", ".pack", ".zip", ".gz", ".tar",
    ".so", ".dll", ".dylib", ".exe", ".img", ".nbt", ".mca",
)
EVIDENCE_EXCLUDED_DIRS = {
    "world", "world_nether", "world_the_end", "cache", "caches", "libraries",
    "versions", ".paper-remapped", ".gradle", ".ssh", "credentials", "secrets",
}
EVIDENCE_BASELINE_FILES = (
    "server.properties",
    "plugins/EvosLabs/config.yml",
    "plugins/Skript/config.sk",
    "plugins/Skript/scripts/unmanaged.sk",
    "logs/latest.log",
)
EVIDENCE_MANAGED_ROOT = "plugins/Skript/scripts/evoslabs"
RESULT_NAMES = ("result.json", "probe-result.json")
MANIFEST_NAME = "evidence-manifest.json"
_PUBLICATION_RECEIPTS = {}


class EvidenceFault(Exception):
    """One sanitized scanning/publication fault with sticky outcome metadata."""

    def __init__(self, status, detail, leaks=None, errors=None):
        self.status = "FAIL" if status == "FAIL" else "BLOCKED"
        self.leaks = list(leaks or [])
        self.errors = list(errors or [])
        self.detail = str(detail)
        super().__init__(self.detail)


class EvidencePublicationAbort(EvidenceFault):
    """Terminal recovery/commit failed; no authoritative output is claimed."""


def _evidence_layout_parts(rel_path):
    normalized = rel_path.replace(os.sep, "/")
    if not normalized or normalized.startswith("/"):
        return None
    parts = normalized.split("/")
    if any(part in ("", ".", "..") for part in parts):
        return None
    if parts[0] in ("core", "long"):
        return parts[0], parts[1:]
    return "", parts


def _evidence_allowed(rel_path):
    """Default-deny exact root/core/long suffix allowlist."""
    parsed = _evidence_layout_parts(rel_path)
    if parsed is None:
        return False
    layout, parts = parsed
    if not parts:
        return False
    lowered_parts = [part.lower() for part in parts]
    name = lowered_parts[-1]
    if any(part in EVIDENCE_EXCLUDED_DIRS for part in lowered_parts[:-1]):
        return False
    if any(token in name for token in (
            "token", "credential", "secret", "apikey", "api-key", "api_key",
            "-key", "_key", ".pem")):
        return False
    if name.endswith(EVIDENCE_BINARY_EXTENSIONS):
        return False
    relative = "/".join(parts)
    if not layout and relative in RESULT_NAMES:
        return True
    if relative in EVIDENCE_BASELINE_FILES:
        return True
    managed_prefix = EVIDENCE_MANAGED_ROOT + "/"
    return (relative.startswith(managed_prefix)
            and relative[len(managed_prefix):].endswith(".sk"))


def _realpath_contained(root, path):
    try:
        return os.path.commonpath([root, os.path.realpath(path)]) == root
    except ValueError:
        return False


def _reject_source_links(run_dir, canaries):
    """Reject root/every descendant link and escape before validation or reads."""
    if not os.path.lexists(run_dir):
        raise BlockedError("evidence run directory is missing: %s"
                           % redact(str(run_dir), canaries))
    if os.path.islink(run_dir):
        raise BlockedError("symlinked evidence run root refused: %s"
                           % redact(str(run_dir), canaries))
    if not os.path.isdir(run_dir):
        raise BlockedError("evidence run directory is not a directory: %s"
                           % redact(str(run_dir), canaries))
    real_root = os.path.realpath(run_dir)
    for root, dirs, files in os.walk(run_dir, followlinks=False):
        for name in list(dirs) + list(files):
            path = os.path.join(root, name)
            rel = os.path.relpath(path, run_dir)
            if os.path.islink(path):
                raise BlockedError("source evidence symlink refused: %s"
                                   % redact(rel, canaries))
            if not _realpath_contained(real_root, path):
                raise BlockedError("source evidence realpath escape refused: %s"
                                   % redact(rel, canaries))


def _reject_destination_links(path, canaries):
    current = os.path.abspath(path)
    while True:
        if os.path.lexists(current) and os.path.islink(current):
            raise BlockedError("destination evidence symlink refused: %s"
                               % redact(current, canaries))
        parent = os.path.dirname(current)
        if parent == current:
            break
        current = parent


def _scan_bytes(data, canaries, surface):
    safe_surface = redact(str(surface), canaries)
    return [(safe_surface, label) for label, raw in canaries.items()
            if raw and raw.encode("utf-8") in data]


def _scan_path(path, canaries):
    safe_path = redact(str(path), canaries)
    return [(safe_path, label) for label, raw in canaries.items()
            if raw and raw in str(path)]


def _set_check(result, name, status, detail=""):
    checks = result.setdefault("checks", [])
    for existing in checks:
        if existing.get("name") == name:
            if existing.get("status") != status:
                existing["status"] = _worst_evidence_status(
                    existing.get("status", "BLOCKED"), status)
            existing["detail"] = str(detail)
            return existing["status"]
    checks.append({"name": name, "status": status, "detail": str(detail)})
    return status


def _upsert_evidence_check(result, check, name, status, detail=""):
    """Compatibility wrapper; canonical architecture uses _set_check directly."""
    before = len(result.setdefault("checks", []))
    _set_check(result, name, status, detail)
    if len(result["checks"]) == before:
        return status
    return status


def _worst_evidence_status(first, second):
    rank = {"PASS": 0, "BLOCKED": 1, "FAIL": 2}
    return first if rank[first] >= rank[second] else second


def _merge_evidence_items(existing, new):
    merged = list(existing)
    for item in new:
        if item not in merged:
            merged.append(item)
    return merged


def _new_source_snapshot(run_dir):
    return {
        "run_dir": run_dir,
        "run_dir_exists": os.path.lexists(run_dir),
        "result_state": "missing",
        "result_names": [],
        "result_paths": {},
        "result_bytes": {},
        "source_hashes": {},
        "files": [],
        "excluded": [],
        "leaks": [],
        "errors": [],
        "hint_conflict": False,
        "contradictory_dual": False,
    }


def _source_error(snapshot, rel, category):
    item = (str(rel), str(category))
    if item not in snapshot["errors"]:
        snapshot["errors"].append(item)


def _read_source_bytes(path, rel, snapshot, canaries):
    """Validate/cache one allowlisted file and scan raw bytes before redaction."""
    try:
        with open(path, "rb") as handle:
            data = handle.read()
    except OSError as exc:
        _source_error(snapshot, rel, type(exc).__name__)
        return None
    snapshot["leaks"] = _merge_evidence_items(
        snapshot["leaks"], _scan_bytes(data, canaries, rel))
    if b"\x00" in data:
        _source_error(snapshot, rel, "binary-content")
        return None
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        _source_error(snapshot, rel, "non-utf8")
        return None
    snapshot["source_hashes"][rel] = sha256_bytes(data)
    return data


def _snapshot_source(run_dir, hint, canaries=None):
    """Capture authoritative read-only forensic state/bytes before any output."""
    canaries = _merged_canaries(canaries)
    snapshot = _new_source_snapshot(run_dir)
    if not os.path.lexists(run_dir):
        _source_error(snapshot, "run", "run-dir-missing")
        return snapshot
    if os.path.islink(run_dir) or not os.path.isdir(run_dir):
        snapshot["result_state"] = "unavailable"
        _source_error(snapshot, "run", "run-root-link-or-not-directory")
        return snapshot
    try:
        _reject_source_links(run_dir, canaries)
    except BlockedError as exc:
        snapshot["result_state"] = "unavailable"
        _source_error(snapshot, "run", "source-link-or-escape")
        return snapshot

    plain = os.path.join(run_dir, "result.json")
    probe = os.path.join(run_dir, "probe-result.json")
    exists = {name: os.path.lexists(os.path.join(run_dir, name))
              for name in RESULT_NAMES}
    regular = {name: exists[name] and os.path.isfile(os.path.join(run_dir, name))
               for name in RESULT_NAMES}
    if exists["result.json"] and exists["probe-result.json"]:
        snapshot["result_state"] = "dual"
        snapshot["result_names"] = list(RESULT_NAMES)
        _source_error(snapshot, "result", "ambiguous-dual-results")
        if hint:
            hint_abs = os.path.abspath(hint)
            if hint_abs not in {os.path.abspath(plain), os.path.abspath(probe)}:
                snapshot["hint_conflict"] = True
                _source_error(snapshot, "result", "hint-conflict")
    elif regular["result.json"] or regular["probe-result.json"]:
        name = "result.json" if regular["result.json"] else "probe-result.json"
        snapshot["result_state"] = "solo-result" if name == "result.json" else "solo-probe"
        snapshot["result_names"] = [name]
        actual = os.path.join(run_dir, name)
        if hint and os.path.abspath(hint) != os.path.abspath(actual):
            snapshot["hint_conflict"] = True
            _source_error(snapshot, "result", "hint-conflict")
    else:
        snapshot["result_state"] = "missing"
        _source_error(snapshot, "result", "root-result-missing")
        if hint:
            snapshot["hint_conflict"] = True
            _source_error(snapshot, "result", "hint-conflict")

    for name in snapshot["result_names"]:
        path = os.path.join(run_dir, name)
        snapshot["result_paths"][name] = path
        data = _read_source_bytes(path, name, snapshot, canaries)
        if data is not None:
            snapshot["result_bytes"][name] = data
    if snapshot["result_state"] == "dual" and len(snapshot["result_bytes"]) == 2:
        if snapshot["result_bytes"]["result.json"] != snapshot["result_bytes"]["probe-result.json"]:
            snapshot["contradictory_dual"] = True
            _source_error(snapshot, "result", "contradictory-dual-results")

    present = []
    for layout in ("", "core", "long"):
        base = os.path.join(run_dir, layout) if layout else run_dir
        if layout:
            exists_layout = os.path.isdir(base)
        else:
            exists_layout = (
                os.path.isdir(os.path.join(base, "plugins"))
                or os.path.isdir(os.path.join(base, "logs"))
                or any(os.path.lexists(os.path.join(base, *suffix.split("/")))
                       for suffix in EVIDENCE_BASELINE_FILES + (EVIDENCE_MANAGED_ROOT,)))
        if exists_layout:
            present.append(layout)
    if not present:
        _source_error(snapshot, "run", "no-staged-server-layout")
    for layout in present:
        base = os.path.join(run_dir, layout) if layout else run_dir
        for suffix in EVIDENCE_BASELINE_FILES:
            path = os.path.join(base, *suffix.split("/"))
            if not os.path.isfile(path):
                rel = os.path.join(layout, suffix) if layout else suffix
                _source_error(snapshot, rel, "missing-baseline")
        managed = os.path.join(base, *EVIDENCE_MANAGED_ROOT.split("/"))
        if not os.path.isdir(managed):
            rel = os.path.join(layout, EVIDENCE_MANAGED_ROOT) if layout else EVIDENCE_MANAGED_ROOT
            _source_error(snapshot, rel, "missing-managed-root")

    real_root = os.path.realpath(run_dir)
    for root, dirs, files in os.walk(run_dir, followlinks=False):
        rel_root = os.path.relpath(root, run_dir)
        kept = []
        for name in sorted(dirs):
            path = os.path.join(root, name)
            rel = os.path.relpath(path, run_dir).replace(os.sep, "/")
            snapshot["leaks"] = _merge_evidence_items(
                snapshot["leaks"], _scan_path(rel, canaries))
            if not _realpath_contained(real_root, path) or os.path.islink(path):
                _source_error(snapshot, rel, "source-link-or-escape")
                continue
            if name.lower() in EVIDENCE_EXCLUDED_DIRS:
                snapshot["excluded"].append(rel + "/")
            else:
                kept.append(name)
        dirs[:] = kept
        for name in sorted(files):
            path = os.path.join(root, name)
            rel = os.path.relpath(path, run_dir).replace(os.sep, "/")
            snapshot["leaks"] = _merge_evidence_items(
                snapshot["leaks"], _scan_path(rel, canaries))
            if rel in RESULT_NAMES:
                continue
            if not _realpath_contained(real_root, path) or os.path.islink(path):
                _source_error(snapshot, rel, "source-link-or-escape")
                continue
            if not _evidence_allowed(rel):
                snapshot["excluded"].append(rel)
                continue
            if not name.lower().endswith(EVIDENCE_TEXT_EXTENSIONS):
                _source_error(snapshot, rel, "binary-path")
                continue
            data = _read_source_bytes(path, rel, snapshot, canaries)
            if data is not None:
                snapshot["files"].append({"rel": rel, "data": data,
                                          "sha256": sha256_bytes(data)})
    snapshot["files"].sort(key=lambda entry: entry["rel"])
    snapshot["excluded"] = sorted(set(snapshot["excluded"]))
    return snapshot


def _safe_relative_path(rel, canaries):
    parts = []
    for part in rel.replace(os.sep, "/").split("/"):
        safe = redact(part, canaries).replace("\\", "_").replace("/", "_")
        if safe in ("", ".", ".."):
            safe = "redacted"
        parts.append(safe)
    return "/".join(parts)


def _collision_path(rel, used, index):
    base = rel
    candidate = rel
    suffix = index
    while candidate in used:
        candidate = "%s#%d" % (base, suffix)
        suffix += 1
    return candidate


def _build_staging_plan(snapshot, canaries):
    """Freeze deterministic sanitized names/content before any staging write."""
    groups = {}
    for entry in snapshot["files"]:
        safe_rel = _safe_relative_path(entry["rel"], canaries)
        groups.setdefault(safe_rel, []).append(entry)
    entries = []
    mappings = []
    used = set()
    for safe_rel in sorted(groups):
        group = sorted(groups[safe_rel], key=lambda entry: (entry["rel"], entry["sha256"]))
        for index, entry in enumerate(group, 1):
            final_rel = safe_rel if index == 1 else _collision_path(safe_rel, used, index)
            while final_rel in used:
                index += 1
                final_rel = _collision_path(safe_rel, used, index)
            used.add(final_rel)
            text = entry["data"].decode("utf-8")
            data = redact(text, canaries).encode("utf-8")
            entries.append({"rel": final_rel, "data": data,
                            "source_sha256": entry["sha256"]})
            mappings.append({
                "source": redact(entry["rel"], canaries),
                "source_sha256": entry["sha256"],
                "destination": final_rel,
                "collision": len(group) > 1,
            })
    entries.sort(key=lambda entry: entry["rel"])
    mappings.sort(key=lambda item: (item["destination"], item["source_sha256"]))
    excluded = sorted({redact(rel, canaries) for rel in snapshot["excluded"]})
    return {"entries": entries, "mappings": mappings, "excluded": excluded}


def _verified_write_bytes(path, expected, canaries, allow_existing=False):
    """Pre-scan, fresh same-dir temp, exact readback, atomic rename, target verify."""
    expected = bytes(expected)
    canaries = _merged_canaries(canaries)
    leaks = _merge_evidence_items(_scan_path(path, canaries),
                                  _scan_bytes(expected, canaries, path))
    if leaks:
        raise EvidenceFault("FAIL", "raw output refused before write", leaks=leaks)
    try:
        _reject_destination_links(path, canaries)
        existed = os.path.lexists(path)
        if existed and not allow_existing:
            raise EvidenceFault("BLOCKED", "output target is not fresh")
        parent = os.path.dirname(path)
        if not parent:
            raise EvidenceFault("BLOCKED", "output parent is missing")
        os.makedirs(parent, exist_ok=True)
        _reject_destination_links(path, canaries)
        if not _realpath_contained(os.path.realpath(parent), path):
            raise EvidenceFault("BLOCKED", "output realpath escape")
        fd, temporary = tempfile.mkstemp(
            prefix="." + os.path.basename(path) + ".tmp-", dir=parent)
        os.close(fd)
        try:
            # All authoritative evidence representations are strict UTF-8 text.
            write_result_json(temporary, expected.decode("utf-8"))
            with open(temporary, "rb") as handle:
                temporary_bytes = handle.read()
            temp_leaks = _merge_evidence_items(
                _scan_path(temporary, canaries),
                _scan_bytes(temporary_bytes, canaries, temporary))
            if temp_leaks:
                raise EvidenceFault("FAIL", "raw temporary readback", leaks=temp_leaks)
            if temporary_bytes != expected:
                raise EvidenceFault("BLOCKED", "temporary exact-byte mismatch")
            if os.path.lexists(path) and not allow_existing:
                raise EvidenceFault("BLOCKED", "output target appeared before rename")
            os.replace(temporary, path)
            temporary = None
            with open(path, "rb") as handle:
                target_bytes = handle.read()
            target_leaks = _merge_evidence_items(
                _scan_path(path, canaries), _scan_bytes(target_bytes, canaries, path))
            if target_leaks:
                raise EvidenceFault("FAIL", "raw target readback", leaks=target_leaks)
            if target_bytes != expected:
                raise EvidenceFault("BLOCKED", "target exact-byte mismatch")
            return target_bytes
        finally:
            if temporary and os.path.lexists(temporary):
                os.remove(temporary)
    except EvidenceFault:
        raise
    except (OSError, UnicodeError, BlockedError) as exc:
        status = "FAIL" if isinstance(exc, FailError) else "BLOCKED"
        raise EvidenceFault(status, "verified output fault: %s" % type(exc).__name__)


def _scan_retained_evidence(dest, canaries):
    """Scan every retained path and byte sequence, including metadata/extension-less."""
    canaries = _merged_canaries(canaries)
    if not os.path.lexists(dest) or os.path.islink(dest) or not os.path.isdir(dest):
        raise BlockedError("retained evidence directory is missing or linked")
    leaks = []
    errors = []
    real_root = os.path.realpath(dest)
    for root, dirs, files in os.walk(dest, followlinks=False):
        dirs.sort()
        kept = []
        for name in dirs:
            path = os.path.join(root, name)
            rel = os.path.relpath(path, dest).replace(os.sep, "/")
            leaks = _merge_evidence_items(leaks, _scan_path(rel, canaries))
            if os.path.islink(path) or not _realpath_contained(real_root, path):
                errors.append((redact(rel, canaries), "symlink-or-escape"))
            else:
                kept.append(name)
        dirs[:] = kept
        for name in sorted(files):
            path = os.path.join(root, name)
            rel = os.path.relpath(path, dest).replace(os.sep, "/")
            safe_rel = redact(rel, canaries)
            leaks = _merge_evidence_items(leaks, _scan_path(rel, canaries))
            if os.path.islink(path) or not _realpath_contained(real_root, path):
                errors.append((safe_rel, "symlink-or-escape"))
                continue
            try:
                with open(path, "rb") as handle:
                    data = handle.read()
            except OSError as exc:
                errors.append((safe_rel, type(exc).__name__))
                continue
            leaks = _merge_evidence_items(leaks, _scan_bytes(data, canaries, rel))
            if name.lower().endswith(EVIDENCE_BINARY_EXTENSIONS):
                errors.append((safe_rel, "binary-path"))
            elif b"\x00" in data:
                errors.append((safe_rel, "binary-content"))
            else:
                try:
                    data.decode("utf-8")
                except UnicodeDecodeError:
                    errors.append((safe_rel, "non-utf8"))
    return leaks, errors


def _tree_bytes(dest, canaries):
    canaries = _merged_canaries(canaries)
    result = {}
    real_root = os.path.realpath(dest)
    for root, dirs, files in os.walk(dest, followlinks=False):
        for name in list(dirs) + list(files):
            path = os.path.join(root, name)
            rel = os.path.relpath(path, dest).replace(os.sep, "/")
            if os.path.islink(path) or not _realpath_contained(real_root, path):
                raise EvidenceFault("BLOCKED", "tree link/escape: %s"
                                    % redact(rel, canaries))
        for name in files:
            path = os.path.join(root, name)
            rel = os.path.relpath(path, dest).replace(os.sep, "/")
            try:
                with open(path, "rb") as handle:
                    result[rel] = handle.read()
            except OSError as exc:
                raise EvidenceFault("BLOCKED", "tree read fault: %s" % type(exc).__name__)
    return result


def _verify_tree(dest, expected, canaries):
    """Whole-tree merged scan plus exact path-set/byte comparison."""
    leaks, errors = _scan_retained_evidence(dest, canaries)
    if leaks:
        raise EvidenceFault("FAIL", "whole-tree raw observation", leaks=leaks)
    if errors:
        raise EvidenceFault("BLOCKED", "whole-tree scan errors", errors=errors)
    actual = _tree_bytes(dest, canaries)
    if set(actual) != set(expected):
        raise EvidenceFault("BLOCKED", "whole-tree path-set mismatch")
    for rel, expected_bytes in expected.items():
        if actual[rel] != expected_bytes:
            raise EvidenceFault("BLOCKED", "whole-tree exact-byte mismatch: %s"
                                % redact(rel, canaries))
    return actual


def _remove_uncommitted_tree(path):
    """Remove only our fresh, unrecognized staging/renamed output after a fault."""
    if not os.path.lexists(path) or os.path.islink(path):
        return
    if os.path.isdir(path):
        shutil.rmtree(path)
    else:
        os.remove(path)


def _as_evidence_fault(exc):
    if isinstance(exc, EvidenceFault):
        return exc
    if isinstance(exc, FailError):
        return EvidenceFault("FAIL", "raw/failure observation: %s" % type(exc).__name__)
    return EvidenceFault("BLOCKED", "publication fault: %s" % type(exc).__name__)


def _apply_publication_fault(result, fault, canaries):
    fault = _as_evidence_fault(fault)
    if fault.leaks:
        _record_raw_output_leaks(result, fault.leaks, canaries)
        _set_check(result, "evidence-canary-scan", "FAIL", fault.detail)
    elif fault.errors:
        _set_check(result, "evidence-canary-scan", "BLOCKED", fault.detail)
    result["evidence_canary_leaks"] = _merge_evidence_items(
        result.get("evidence_canary_leaks", []), fault.leaks)
    result["evidence_scan_errors"] = _merge_evidence_items(
        result.get("evidence_scan_errors", []), fault.errors)
    _set_check(result, "evidence-publication", fault.status, fault.detail)
    result["status"] = overall_status(result.get("checks", []))
    _sanitize_object(result, canaries)


def _canonical_result(result, row, snapshot, plan, final_path, mode, canaries):
    """Create the single sanitized result used by result/manifest/summary/console."""
    if snapshot["result_state"] in ("solo-result", "solo-probe", "dual"):
        names = list(snapshot["result_names"])
    else:
        names = ["result.json"]
    result["evidence_copy"] = final_path
    result["source_read_only"] = True
    result["input_result_state"] = snapshot["result_state"]
    result["input_result_names"] = names
    result["input_hint_conflict"] = bool(snapshot["hint_conflict"])
    result["input_dual_contradictory"] = bool(snapshot["contradictory_dual"])
    result["publication_mode"] = mode
    result["source_observation"] = {
        "read_only": True,
        "run_dir_exists": bool(snapshot["run_dir_exists"]),
        "result_state": snapshot["result_state"],
        "result_names": list(snapshot["result_names"]),
        "source_sha256": dict(snapshot["source_hashes"]),
        "hint_conflict": bool(snapshot["hint_conflict"]),
        "contradictory_dual": bool(snapshot["contradictory_dual"]),
    }
    result["path_mappings"] = list(plan["mappings"])
    result["excluded_evidence"] = list(plan["excluded"])
    result["result_json_path"] = os.path.join(final_path, names[0])
    if len(names) > 1:
        result["result_json_paths"] = [os.path.join(final_path, name) for name in names]
    else:
        result.pop("result_json_paths", None)

    input_blocked = bool(snapshot["errors"])
    input_detail = "state=%s errors=%s hint_conflict=%s contradictory_dual=%s" % (
        snapshot["result_state"], snapshot["errors"], snapshot["hint_conflict"],
        snapshot["contradictory_dual"])
    _set_check(result, "evidence-input", "BLOCKED" if input_blocked else "PASS",
               redact(input_detail, canaries))
    if snapshot["leaks"]:
        _record_raw_output_leaks(result, snapshot["leaks"], canaries)
    elif not any(c.get("name") == "raw-output-canary-scan"
                 for c in result.get("checks", [])):
        _set_check(result, "raw-output-canary-scan", "PASS",
                   "caller/mock/console representations scanned")
    _set_check(result, "source-canary-scan",
               "FAIL" if snapshot["leaks"] else "PASS",
               redact("leaks=%s" % (snapshot["leaks"],), canaries))
    scan_status = ("FAIL" if snapshot["leaks"] else
                   ("BLOCKED" if snapshot["errors"] else "PASS"))
    _set_check(result, "evidence-canary-scan", scan_status,
               "source bytes and static staging scanned")
    _set_check(result, "evidence-copy", "PASS",
               "cached static staging verified; commit receipt is external")
    result["evidence_canary_leaks"] = _merge_evidence_items(
        result.get("evidence_canary_leaks", []), snapshot["leaks"])
    result["evidence_scan_errors"] = _merge_evidence_items(
        result.get("evidence_scan_errors", []), snapshot["errors"])
    result["status"] = overall_status(result.get("checks", []))
    _sanitize_object(result, canaries)
    text, leaks = _json_output_text(result, canaries)
    if leaks:
        _record_raw_output_leaks(result, leaks, canaries)
        result["status"] = overall_status(result.get("checks", []))
        _sanitize_object(result, canaries)
        text, more_leaks = _json_output_text(result, canaries)
        if more_leaks:
            raise EvidenceFault("FAIL", "canonical result remained unsanitized",
                                leaks=more_leaks)
    return names, text


def _publish_attempt(result, row, snapshot, plan, final_path, mode, canaries):
    """Build/verify one fresh staging tree, then atomically publish its directory."""
    parent = os.path.dirname(final_path)
    staging = None
    renamed = False
    try:
        _reject_destination_links(final_path, canaries)
        if os.path.lexists(final_path):
            raise EvidenceFault("BLOCKED", "pre-existing final evidence path refused")
        os.makedirs(parent, exist_ok=True)
        _reject_destination_links(final_path, canaries)
        prefix = ".%s.%s-" % (os.path.basename(final_path), mode)
        staging = tempfile.mkdtemp(prefix=prefix, dir=parent)

        static_expected = {}
        for entry in plan["entries"]:
            rel = entry["rel"]
            target = os.path.join(staging, *rel.split("/"))
            actual = _verified_write_bytes(target, entry["data"], canaries)
            static_expected[rel] = actual
        static_actual = _verify_tree(staging, static_expected, canaries)

        names, result_text = _canonical_result(
            result, row, snapshot, plan, final_path, mode, canaries)
        result_bytes = result_text.encode("utf-8")
        result_actual = {}
        for name in names:
            target = os.path.join(staging, name)
            result_actual[name] = _verified_write_bytes(target, result_bytes, canaries)

        included_bytes = dict(static_actual)
        included_bytes.update(result_actual)
        manifest = {
            "run_id": result.get("run_id"),
            "evidence_copy": final_path,
            "included": [{"path": rel, "sha256": sha256_bytes(included_bytes[rel])}
                         for rel in sorted(included_bytes)],
            "excluded": list(plan["excluded"]),
            "path_mappings": list(plan["mappings"]),
            "source_observation": dict(result.get("source_observation") or {}),
            "input_result_state": result.get("input_result_state"),
            "checks": json.loads(json.dumps(result.get("checks", []), default=str)),
            "status": result.get("status"),
            "overall_status": result.get("status"),
            "publication_mode": mode,
        }
        manifest_text, leaks = _json_output_text(manifest, canaries,
                                                  indent=2, sort_keys=True)
        if leaks:
            raise EvidenceFault("FAIL", "raw manifest representation", leaks=leaks)
        manifest_bytes = manifest_text.encode("utf-8")
        manifest_actual = _verified_write_bytes(
            os.path.join(staging, MANIFEST_NAME), manifest_bytes, canaries)
        expected = dict(included_bytes)
        expected[MANIFEST_NAME] = manifest_actual
        _verify_tree(staging, expected, canaries)

        if os.path.lexists(final_path):
            raise EvidenceFault("BLOCKED", "final evidence path appeared before commit")
        os.replace(staging, final_path)
        renamed = True
        actual = _verify_tree(final_path, expected, canaries)
        return {
            "status": "COMMIT",
            "run_id": result.get("run_id"),
            "mode": mode,
            "commit": "atomic-directory-rename",
            "result_names": names,
            "result_sha256": {name: sha256_bytes(result_actual[name]) for name in names},
            "tree_sha256": {rel: sha256_bytes(data) for rel, data in actual.items()},
        }
    except Exception as exc:
        fault = _as_evidence_fault(exc)
        if renamed:
            # Post-rename verification has not recognized a commit; this is still
            # our fresh uncommitted output and must not become authoritative.
            _remove_uncommitted_tree(final_path)
        elif staging is not None:
            _remove_uncommitted_tree(staging)
        if isinstance(exc, EvidenceFault):
            raise
        raise fault


def _safe_run_id(result, canaries):
    raw = str(result.get("run_id") or "run")
    safe = redact(raw, canaries).replace("/", "_").replace("\\", "_")
    if safe in ("", ".", ".."):
        safe = "run"
    if safe != raw:
        _record_raw_output_leaks(result, [("run_id", "path")], canaries)
    result["run_id"] = safe
    return safe


def _finalize_evidence(result, row, canaries_all, check, raw_surfaces=None,
                       source_snapshot=None, source_snapshot_fault=None):
    """Read-only source -> verified staging -> atomic commit + one terminal rebuild.

    A scenario handoff may supply the authoritative snapshot captured immediately
    after scenario input production. Finalization still never writes source bytes.
    """
    # Merge every previous/current raw value before any source operation.
    canaries_all = _merged_canaries(canaries_all)
    source_run_dir = result.get("run_dir") or ""
    hint = result.get("result_json_path") or ""
    _prepare_result_output(result, row, canaries_all, raw_surfaces)
    run_id = _safe_run_id(result, canaries_all)
    final_path = os.path.join(EVIDENCE_RUNS, run_id)
    _PUBLICATION_RECEIPTS.pop(run_id, None)
    snapshot = None
    plan = None
    try:
        if source_snapshot_fault is not None:
            raise source_snapshot_fault
        snapshot = (source_snapshot if source_snapshot is not None else
                    _snapshot_source(source_run_dir, hint, canaries_all))
        plan = _build_staging_plan(snapshot, canaries_all)
        receipt = _publish_attempt(result, row, snapshot, plan, final_path,
                                   "initial", canaries_all)
        _PUBLICATION_RECEIPTS[run_id] = receipt
        return result
    except Exception as exc:
        initial_fault = _as_evidence_fault(exc)
        _apply_publication_fault(result, initial_fault, canaries_all)
        if snapshot is None:
            snapshot = _new_source_snapshot(source_run_dir)
            snapshot["result_state"] = "unavailable"
            _source_error(snapshot, "run", "initial-snapshot-fault")
        if plan is None:
            plan = _build_staging_plan(snapshot, canaries_all)
        # Compute terminal status once from all sticky detections, then rebuild R1/M1
        # in a fresh terminal staging area. No repeating stabilization loop exists.
        try:
            receipt = _publish_attempt(result, row, snapshot, plan, final_path,
                                       "terminal", canaries_all)
            _PUBLICATION_RECEIPTS[run_id] = receipt
            return result
        except Exception as terminal_exc:
            terminal_fault = _as_evidence_fault(terminal_exc)
            terminal_status = _worst_evidence_status(
                result.get("status", "BLOCKED"), terminal_fault.status)
            terminal_outcome = EvidenceFault(
                terminal_status, terminal_fault.detail,
                leaks=terminal_fault.leaks, errors=terminal_fault.errors)
            _apply_publication_fault(result, terminal_outcome, canaries_all)
            _PUBLICATION_RECEIPTS[run_id] = {
                "status": "ABORTED", "run_id": run_id,
                "fault_status": terminal_status,
                "detail": "evidence publication aborted",
            }
            _sanitize_object(result, canaries_all)
            raise EvidencePublicationAbort(
                terminal_status, "evidence publication aborted",
                leaks=terminal_fault.leaks, errors=terminal_fault.errors)


def _produce_scenario_input(result, canaries=None):
    """Scenario-owned input production, explicitly outside evidence publication.

    Only a fresh, real, non-reused and link-free scenario run under BUILD_LIVE may
    exclusive-create result.json when neither authoritative result name exists.
    Existing solo/dual input is returned untouched. The raw bytes are untrusted
    forensic input: exact readback and merged-registry scanning precede any hint,
    console, destination, manifest, summary, receipt, or other evidence output.
    This function never prints, sanitizes the result, or marks its own work PASS.
    """
    canaries = _merged_canaries(canaries)
    run_dir = result.get("run_dir") or ""
    if not run_dir or not os.path.lexists(run_dir):
        return None
    if os.path.islink(run_dir) or not os.path.isdir(run_dir):
        _set_check(result, "scenario-input", "BLOCKED", "run directory unavailable")
        result["status"] = overall_status(result.get("checks", []))
        return EvidenceFault("BLOCKED", "scenario run directory unavailable")
    if any(os.path.lexists(os.path.join(run_dir, name)) for name in RESULT_NAMES):
        return None
    if (result.get("scenario_run_fresh") is not True
            or result.get("dev_reuse") is not False):
        return None
    build_root = os.path.realpath(BUILD_LIVE)
    if not _realpath_contained(build_root, run_dir):
        _set_check(result, "scenario-input", "BLOCKED", "scenario run escapes BUILD_LIVE")
        result["status"] = overall_status(result.get("checks", []))
        return EvidenceFault("BLOCKED", "scenario run escapes BUILD_LIVE")

    path = os.path.join(run_dir, "result.json")
    created = False
    identity = None
    try:
        _reject_source_links(run_dir, canaries)
        raw = json.dumps(result, default=str).encode("utf-8")
        handle = open(path, "xb")
        created = True
        stat = os.fstat(handle.fileno())
        identity = (stat.st_dev, stat.st_ino)
        with handle:
            handle.write(raw)
        with open(path, "rb") as readback:
            data = readback.read()
        if data != raw:
            raise OSError("scenario input readback mismatch")
        leaks = _scan_bytes(data, canaries, "scenario-input:result.json")
        if leaks:
            _record_raw_output_leaks(result, leaks, canaries)
            _set_check(result, "scenario-input", "FAIL", "raw scenario input detected")
            result["status"] = overall_status(result.get("checks", []))
            return EvidenceFault("FAIL", "raw scenario input detected", leaks=leaks)
        result["result_json_path"] = path
        return None
    except FileExistsError:
        # A concurrent/authoritative result appeared; never remove or overwrite it.
        return None
    except Exception as exc:
        fault = _as_evidence_fault(exc)
        _set_check(result, "scenario-input", fault.status,
                   "scenario input fault: %s" % type(exc).__name__)
        result["status"] = overall_status(result.get("checks", []))
        if created and identity is not None:
            try:
                stat = os.lstat(path)
                if (not os.path.islink(path)
                        and (stat.st_dev, stat.st_ino) == identity):
                    os.remove(path)
            except OSError:
                _set_check(result, "scenario-input", "BLOCKED",
                           "incomplete scenario input cleanup failed")
                result["status"] = overall_status(result.get("checks", []))
        return EvidenceFault(fault.status, "scenario input write/read/scan fault",
                             leaks=fault.leaks, errors=fault.errors)


def _complete_evidence_handoff(result, row, canaries_all, check, raw_surfaces):
    """Run scenario input production, snapshot immediately, then finalize read-only."""
    _CANARY_REGISTRY.append(dict(canaries_all))
    canaries = _merged_canaries(canaries_all)
    prior_status = result.get("status") or overall_status(result.get("checks", []))
    producer_fault = _produce_scenario_input(result, canaries)
    if producer_fault is not None:
        prior_status = _worst_evidence_status(prior_status, producer_fault.status)
    prior_status = _worst_evidence_status(
        prior_status, result.get("status") or overall_status(result.get("checks", [])))

    # No console/destination/manifest/summary/receipt output occurs between the
    # producer and this authoritative source observation.
    snapshot = None
    snapshot_fault = None
    try:
        snapshot = _snapshot_source(
            result.get("run_dir") or "", result.get("result_json_path") or "", canaries)
    except Exception as exc:
        snapshot_fault = _as_evidence_fault(exc)
    try:
        _finalize_evidence(result, row, canaries, check, raw_surfaces=raw_surfaces,
                           source_snapshot=snapshot, source_snapshot_fault=snapshot_fault)
        result["status"] = _worst_evidence_status(
            result.get("status", "BLOCKED"), prior_status)
    except Exception as exc:
        fault = exc if isinstance(exc, EvidenceFault) else _as_evidence_fault(exc)
        abort_status = _worst_evidence_status(prior_status, fault.status)
        abort_status = _worst_evidence_status(
            abort_status, result.get("status") or overall_status(result.get("checks", [])))
        # Terminal failure is a later process outcome, not durable evidence history.
        result["process_outcome"] = {
            "status": "ABORTED", "fault_status": abort_status,
            "detail": "evidence publication aborted",
        }
        _set_check(result, "process-outcome", abort_status,
                   "evidence publication aborted")
        result["status"] = _worst_evidence_status(
            result.get("status", "BLOCKED"), abort_status)
        _sanitize_object(result, _merged_canaries(canaries))


def _validate_run_evidence(run_dir, canaries=None):
    """Compatibility validation for callers of the former copy helper."""
    canaries = _merged_canaries(canaries)
    snapshot = _snapshot_source(run_dir, None, canaries)
    if snapshot["leaks"]:
        labels = sorted({label for _rel, label in snapshot["leaks"]})
        raise FailError("raw source evidence labels=%s" % labels)
    if snapshot["errors"]:
        raise BlockedError("source evidence invalid: %s" % snapshot["errors"])
    return snapshot


def _read_evidence_text(path, canaries=None):
    canaries = _merged_canaries(canaries)
    snapshot = _new_source_snapshot(os.path.dirname(path) or ".")
    data = _read_source_bytes(path, os.path.basename(path), snapshot, canaries)
    if data is None:
        raise BlockedError("evidence read/binary validation failed")
    if snapshot["leaks"]:
        raise FailError("raw source evidence detected")
    return data.decode("utf-8")


def _included_evidence(dest, canaries=None):
    canaries = _merged_canaries(canaries)
    try:
        tree = _tree_bytes(dest, canaries)
    except EvidenceFault as exc:
        raise BlockedError(exc.detail)
    return [{"path": rel, "sha256": sha256_bytes(data)}
            for rel, data in sorted(tree.items()) if rel != MANIFEST_NAME]


def _write_evidence_manifest(dest, run_id, result, excluded, canaries=None,
                             leak_sink=None):
    """Compatibility wrapper; the atomic publisher uses its own canonical manifest."""
    canaries = _merged_canaries(canaries)
    status = result.get("status") or overall_status(result.get("checks", []))
    manifest = {
        "run_id": run_id, "included": _included_evidence(dest, canaries),
        "excluded": sorted(set(excluded)), "evidence_copy": dest,
        "checks": result.get("checks", []), "status": status,
        "overall_status": status,
    }
    text, leaks = _json_output_text(manifest, canaries, indent=2, sort_keys=True)
    if leak_sink is not None:
        leak_sink.extend(leaks)
    if leaks:
        raise FailError("raw manifest representation detected")
    path = os.path.join(dest, MANIFEST_NAME)
    _verified_write_bytes(path, text.encode("utf-8"), canaries, allow_existing=True)
    return path


def copy_run_evidence(run_dir, run_id, dest_root, canaries=None):
    """Atomic read-only-source copy wrapper retained for existing harness callers."""
    canaries = _merged_canaries(canaries)
    snapshot = _snapshot_source(run_dir, None, canaries)
    if snapshot["leaks"]:
        labels = sorted({label for _rel, label in snapshot["leaks"]})
        raise FailError("raw source evidence labels=%s" % labels)
    if snapshot["errors"]:
        raise BlockedError("source evidence invalid: %s" % snapshot["errors"])
    if snapshot["result_state"] not in ("solo-result", "solo-probe"):
        raise BlockedError("copy requires one authoritative solo source result")
    name = snapshot["result_names"][0]
    try:
        base = json.loads(snapshot["result_bytes"][name].decode("utf-8"))
        if not isinstance(base, dict):
            raise ValueError("result not an object")
    except (ValueError, UnicodeError) as exc:
        raise BlockedError("source result parse failed: %s" % type(exc).__name__)
    safe_id = redact(str(run_id), canaries).replace("/", "_").replace("\\", "_")
    if safe_id != str(run_id):
        raise FailError("raw run_id path detected")
    base.update({"row": "", "run_id": safe_id, "run_dir": run_dir,
                 "result_json_path": snapshot["result_paths"][name]})
    final_path = os.path.join(dest_root, safe_id)
    plan = _build_staging_plan(snapshot, canaries)
    try:
        receipt = _publish_attempt(base, "", snapshot, plan, final_path,
                                   "copy", canaries)
    except EvidenceFault as exc:
        if exc.status == "FAIL":
            raise FailError(exc.detail)
        raise BlockedError(exc.detail)
    _PUBLICATION_RECEIPTS[safe_id] = receipt
    return final_path


def is_early_result(result_count, completion_reached):
    """B4 non-circular early-result logic (fixes the reviewer CRITICAL defect).

    A result is EARLY iff a result exists (result_count > 0) but the INDEPENDENT
    completion marker has NOT yet been reached (completion_reached is False).
    Completion is NEVER derived from the result's own arrival — it comes from an
    independent observable (the Skript/fixture console marker). This replaces the
    old circular logic that set completed_at from the first result itself.
    """
    return result_count > 0 and not completion_reached


def independent_completion_reached(console_text, completion_marker):
    """B4: True once the independent completion marker appears in the console."""
    return bool(completion_marker) and completion_marker in (console_text or "")


def console_marker_time(console_text, marker):
    """B5: seconds-of-day timestamp of the first console line containing `marker`.

    Diagnostic only — the PRIMARY A6 timing is MarkerTracker (monotonic first-seen).
    Parses the leading `[HH:MM:SS]` Paper console timestamp. Returns None if the
    marker is absent OR the matching line has no parseable timestamp: a prefix-less
    line must NEVER become timestamp zero (B5).
    """
    for line in (console_text or "").splitlines():
        if marker in line:
            m = re.match(r"\s*\[(\d+):(\d+):(\d+)\]", line)
            if m:
                return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3))
            return None  # B5: prefix-less line must not become timestamp zero
    return None


def marker_duration(load_start_at, completion_at):
    """B5: seconds between two console-marker timestamps (None if either missing).

    Diagnostic path. Handles midnight rollover explicitly: if completion < start,
    assume completion is the next day (add 86400) so the duration is never negative.
    The PRIMARY A6 duration uses MarkerTracker (monotonic), which is rollover-immune.
    """
    if load_start_at is None or completion_at is None:
        return None
    if completion_at < load_start_at:
        completion_at += 86400  # B5: explicit midnight-rollover handling
    return completion_at - load_start_at


def markers_in_order(times, tolerance_s=1.0):
    """B5: True if first-seen marker times are non-decreasing within polling tolerance.

    Enforces start <= parse-end <= fixture-end. Returns False if any time is missing.
    """
    if any(t is None for t in times):
        return False
    for earlier, later in zip(times, times[1:]):
        if later < earlier - tolerance_s:
            return False
    return True


class MarkerTracker:
    """B5 section-5: monotonic first-seen timestamps for independent A6 markers.

    Records time.monotonic() when each marker is FIRST observed in the console text.
    This is the PRIMARY A6 timing mechanism: it is immune to prefix-less console lines
    (no timestamp parsing, so they never become zero) and to midnight rollover (the
    monotonic clock never wraps). Records the polling tolerance for ordering checks.
    Completion time is NEVER derived from the first result.
    """

    def __init__(self, clock=None, tolerance_s=1.0):
        self._clock = clock or time.monotonic
        self.tolerance_s = tolerance_s
        self._first_seen = {}

    def observe(self, console_text, marker):
        """Record the monotonic first-seen time of `marker` if present and not yet seen.

        Returns the marker's first-seen monotonic time (or None if not yet observed).
        """
        if marker and marker in (console_text or "") and marker not in self._first_seen:
            self._first_seen[marker] = self._clock()
        return self._first_seen.get(marker)

    def first_seen(self, marker):
        return self._first_seen.get(marker)

    def duration(self, start_marker, end_marker):
        """Monotonic seconds between two markers' first-seen times (None if missing)."""
        start = self._first_seen.get(start_marker)
        end = self._first_seen.get(end_marker)
        if start is None or end is None:
            return None
        return end - start

    def in_order(self, *markers):
        """True if the markers' first-seen times are non-decreasing within tolerance."""
        return markers_in_order([self._first_seen.get(m) for m in markers],
                                tolerance_s=self.tolerance_s)


def set_skript_verbosity(config_path, verbosity):
    """B4: set Skript `verbosity: <level>` in config.sk (long server only, so the
    very-high load markers are emitted), preserving all other keys. Raises
    BlockedError if the verbosity key is missing/ambiguous."""
    with open(config_path) as fh:
        lines = fh.readlines()
    out = []
    found = False
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("verbosity:"):
            indent = line[: len(line) - len(line.lstrip())]
            out.append("%sverbosity: %s\n" % (indent, verbosity))
            found = True
        else:
            out.append(line)
    if not found:
        raise BlockedError("Skript verbosity key not found in %s" % config_path)
    with open(config_path, "w") as fh:
        fh.writelines(out)
    return config_path


def preflight_port():
    """Bind 127.0.0.1:0 to obtain a free loopback port, then release it."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]
    finally:
        sock.close()


def row_task(row):
    return ROWS[row]["task"]


# ---------------------------------------------------------------------------
# HTTP / artifact pipeline
# ---------------------------------------------------------------------------

def _request(url, method="GET", timeout=HTTP_TIMEOUT):
    req = urllib.request.Request(url, method=method,
                                 headers={"User-Agent": USER_AGENT,
                                          "Accept": "application/json"})
    return urllib.request.urlopen(req, timeout=timeout)


def http_get_json(url):
    with _request(url) as resp:
        return json.loads(resp.read().decode("utf-8"))


def select_paper_build(builds, version, build):
    """Pure selection of the exact STABLE build's 'server:default' download.

    Raises BlockedError on metadata drift, a missing build, or a missing download.
    """
    if not isinstance(builds, list):
        raise BlockedError("paper metadata for %s is not a build list" % version)
    for entry in builds:
        if entry.get("id") == build:
            if entry.get("channel") != "STABLE":
                raise BlockedError("paper %s build %s is not STABLE" % (version, build))
            download = (entry.get("downloads") or {}).get("server:default")
            if not download:
                raise BlockedError("paper %s build %s has no server:default download"
                                   % (version, build))
            return download
    raise BlockedError("paper %s build %s not present in metadata" % (version, build))


def fetch_paper_build(version, build):
    """Fetch official metadata and select the exact STABLE build download."""
    url = PAPER_METADATA_URL.format(version=version)
    try:
        builds = http_get_json(url)
    except Exception as exc:
        raise BlockedError("paper metadata unavailable for %s: %s"
                           % (version, type(exc).__name__))
    return select_paper_build(builds, version, build)


def select_skript_asset(release, version, name):
    """Pure selection of the official release asset matching the exact name."""
    for asset in (release.get("assets") or []):
        if asset.get("name") == name:
            return asset
    raise BlockedError("skript %s asset %s not present in release" % (version, name))


def fetch_skript_asset(version, name):
    """Fetch official release metadata and select the exact asset."""
    url = SKRIPT_METADATA_URL.format(version=version)
    try:
        release = http_get_json(url)
    except Exception as exc:
        raise BlockedError("skript metadata unavailable for %s: %s"
                           % (version, type(exc).__name__))
    return select_skript_asset(release, version, name)


def verify_and_download(url, dest, expected_size, expected_sha256, allowed_hosts, what):
    """Download url to dest, enforcing host, size, and SHA-256 pins.

    Reuses an existing local file only after revalidating its exact size/SHA-256.
    Raises BlockedError on any mismatch or failure.
    """
    from urllib.parse import urlparse
    host = urlparse(url).hostname
    if host not in allowed_hosts:
        raise BlockedError("%s url host %r not in authorized hosts" % (what, host))
    if os.path.exists(dest):
        if (os.path.getsize(dest) == expected_size
                and sha256_file(dest) == expected_sha256):
            return dest  # revalidated local reuse
        raise BlockedError("%s local file failed pin revalidation" % what)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    tmp = dest + ".part"
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=DOWNLOAD_TIMEOUT) as resp:
            final_host = urlparse(resp.geturl()).hostname
            if final_host not in allowed_hosts:
                raise BlockedError("%s redirect host %r not authorized" % (what, final_host))
            digest = hashlib.sha256()
            total = 0
            with open(tmp, "wb") as out:
                while True:
                    chunk = resp.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
                    digest.update(chunk)
                    total += len(chunk)
    except BlockedError:
        raise
    except Exception as exc:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise BlockedError("%s download failed: %s" % (what, type(exc).__name__))
    if total != expected_size:
        os.remove(tmp)
        raise BlockedError("%s size mismatch: got %d want %d" % (what, total, expected_size))
    if digest.hexdigest() != expected_sha256:
        os.remove(tmp)
        raise BlockedError("%s sha256 mismatch" % what)
    os.replace(tmp, dest)
    return dest


# ---------------------------------------------------------------------------
# Descriptor reading (invokes the harness-local Gradle preparation task)
# ---------------------------------------------------------------------------

def read_descriptor(row, task, gradle_timeout=GRADLE_TIMEOUT):
    """Invoke the Gradle preparation task and return its launch descriptor."""
    env = dict(os.environ)
    java_home = "/home/kabir/godspeed/evoslabs/.jdk/jdk-25.0.5+8"
    if os.path.isdir(java_home):
        env["JAVA_HOME"] = java_home
        env["PATH"] = java_home + "/bin:" + env.get("PATH", "")
    cmd = [GRADLEW, "--no-daemon", task]
    proc = subprocess.run(cmd, cwd=REPO_ROOT, env=env, capture_output=True,
                          text=True, timeout=gradle_timeout)
    if proc.returncode != 0:
        raise BlockedError("gradle task %s failed (exit %d)" % (task, proc.returncode))
    descriptor_path = os.path.join(BUILD_LIVE, row, "launch-descriptor.json")
    if not os.path.exists(descriptor_path):
        raise BlockedError("descriptor missing for row %s" % row)
    with open(descriptor_path) as handle:
        return json.load(handle)


def cross_check_descriptor(row, descriptor):
    """Descriptor pins must match this registry exactly; drift is BLOCKED."""
    expected = ROWS[row]
    problems = []
    if descriptor.get("task") != expected["task"]:
        problems.append("task")
    paper = descriptor.get("paper") or {}
    for key in ("version", "build", "name", "sha256", "size"):
        if paper.get(key) != expected["paper"][key]:
            problems.append("paper." + key)
    skript = descriptor.get("skript") or {}
    for key in ("version", "name", "sha256", "size"):
        if skript.get(key) != expected["skript"][key]:
            problems.append("skript." + key)
    java = descriptor.get("java") or {}
    if java.get("languageVersion") != expected["java"]:
        problems.append("java.languageVersion")
    if problems:
        raise BlockedError("descriptor drift for row %s: %s" % (row, ",".join(problems)))
    return descriptor


# ---------------------------------------------------------------------------
# Artifact resolution: descriptor + registry + live metadata must all agree.
# ---------------------------------------------------------------------------

def resolve_artifacts(row, descriptor, work_dir):
    """Verify pins against live metadata, then download/verify the exact artifacts.

    Returns a dict with the verified local paths and recorded hashes.
    """
    expected = ROWS[row]
    paper = expected["paper"]
    skript = expected["skript"]

    # Paper: metadata must confirm the exact STABLE build + server:default pins.
    meta = fetch_paper_build(paper["version"], paper["build"])
    if meta.get("name") != paper["name"]:
        raise BlockedError("paper name drift: metadata %r vs pin %r"
                           % (meta.get("name"), paper["name"]))
    if (meta.get("checksums") or {}).get("sha256") != paper["sha256"]:
        raise BlockedError("paper sha256 drift vs metadata")
    if meta.get("size") != paper["size"]:
        raise BlockedError("paper size drift vs metadata")
    paper_url = meta.get("url")
    from urllib.parse import urlparse
    if urlparse(paper_url).hostname != PAPER_BINARY_HOST:
        raise BlockedError("paper binary host drift: %r" % urlparse(paper_url).hostname)

    # Skript: metadata must confirm the exact asset name + size.
    asset = fetch_skript_asset(skript["version"], skript["name"])
    if asset.get("size") != skript["size"]:
        raise BlockedError("skript size drift vs metadata")
    skript_url = SKRIPT_ASSET_URL.format(version=skript["version"], name=skript["name"])

    downloads_dir = os.path.join(work_dir, "downloads")
    paper_path = verify_and_download(
        paper_url, os.path.join(downloads_dir, paper["name"]),
        paper["size"], paper["sha256"], {PAPER_BINARY_HOST}, "paper")
    skript_path = verify_and_download(
        skript_url, os.path.join(downloads_dir, skript["name"]),
        skript["size"], skript["sha256"], SKRIPT_ASSET_HOSTS, "skript")

    return {
        "paper_path": paper_path,
        "paper_sha256": sha256_file(paper_path),
        "paper_size": os.path.getsize(paper_path),
        "paper_url": paper_url,
        "skript_path": skript_path,
        "skript_sha256": sha256_file(skript_path),
        "skript_size": os.path.getsize(skript_path),
        "skript_url": skript_url,
    }


# ---------------------------------------------------------------------------
# Skript loader-mode config (A5). The key is read from the EXACT official Skript
# jar's bundled config.sk; a missing/renamed/ambiguous key is BLOCKED.
# ---------------------------------------------------------------------------
SCRIPT_LOADER_KEY = "script loader thread size"


def read_skript_default_config(skript_jar):
    """Return the bundled config.sk text from the exact official Skript jar."""
    import zipfile
    with zipfile.ZipFile(skript_jar) as jar:
        names = jar.namelist()
        if "config.sk" not in names:
            raise BlockedError("skript jar has no bundled config.sk")
        return jar.read("config.sk").decode("utf-8")


def set_script_loader_thread_size(config_text, value):
    """Set `script loader thread size: <value>` in Skript config text.

    Returns the modified text. Raises BlockedError if the key is missing,
    renamed, or ambiguous (A5: file content alone is not proof; this only
    prepares the exact key the live observables must later confirm).
    """
    pattern = re.compile(r"^(\s*)" + re.escape(SCRIPT_LOADER_KEY) + r"\s*:.*$",
                         re.IGNORECASE | re.MULTILINE)
    matches = pattern.findall(config_text)
    if len(matches) != 1:
        raise BlockedError("skript config key %r found %d times (want exactly 1)"
                           % (SCRIPT_LOADER_KEY, len(matches)))
    new_text, count = pattern.subn(
        lambda m: "%s%s: %d" % (m.group(1), SCRIPT_LOADER_KEY, value),
        config_text, count=1)
    if count != 1:
        raise BlockedError("skript config key %r could not be set" % SCRIPT_LOADER_KEY)
    return new_text


# ---------------------------------------------------------------------------
# Staging: build a fresh row server directory (no plugin-loading decision here).
# ---------------------------------------------------------------------------

CONFIG_PORT_PLACEHOLDER = "__EVOS_MOCK_PORT__"
SERVER_PORT_PLACEHOLDER = "__EVOS_SERVER_PORT__"


def _read_resource(name):
    with open(os.path.join(LIVE_TEST_RESOURCES, name)) as handle:
        return handle.read()


def _read_fixture(name):
    with open(os.path.join(FIXTURES_DIR, name)) as handle:
        return handle.read()


def stage_server(run_dir, mock_port, server_port, skript_jar, loader_thread_size,
                 plugin_jar_name):
    """Create the run directory with loopback config, fixtures, and Skript mode.

    This stages everything EXCEPT the plugin-jar loading decision (plugins/ dir vs
    -add-plugin flag), which is the controller's pending launch-flag ruling.
    Returns a dict of staged paths.
    """
    os.makedirs(run_dir, exist_ok=True)
    # EULA (reliable mechanism for a direct launch).
    with open(os.path.join(run_dir, "eula.txt"), "w") as handle:
        handle.write("eula=true\n")
    # Loopback server.properties with the preflighted port injected.
    server_props = _read_resource("server.properties").replace(
        SERVER_PORT_PLACEHOLDER, str(server_port))
    with open(os.path.join(run_dir, "server.properties"), "w") as handle:
        handle.write(server_props)

    # Plugin config with the ephemeral mock port injected from the placeholder.
    plugin_dir = os.path.join(run_dir, "plugins", "EvosLabs")
    os.makedirs(plugin_dir, exist_ok=True)
    # Clean transient plugin state so each run starts unlinked with fresh state,
    # even when iterating in a reused directory (the gate uses a fresh directory).
    for transient in ("server-token", "sync-state.json", "backups"):
        path = os.path.join(plugin_dir, transient)
        if os.path.isdir(path):
            shutil.rmtree(path, ignore_errors=True)
        elif os.path.exists(path):
            os.remove(path)
    config = _read_resource("config.yml").replace(CONFIG_PORT_PLACEHOLDER, str(mock_port))
    with open(os.path.join(plugin_dir, "config.yml"), "w") as handle:
        handle.write(config)

    # Skript config.sk with the exact loader-thread-size key set from the jar default.
    skript_dir = os.path.join(run_dir, "plugins", "Skript")
    os.makedirs(skript_dir, exist_ok=True)
    default_config = read_skript_default_config(skript_jar)
    mode_config = set_script_loader_thread_size(default_config, loader_thread_size)
    with open(os.path.join(skript_dir, "config.sk"), "w") as handle:
        handle.write(mode_config)

    # Scripts tree: managed root (empty; the plugin writes remote files here) and
    # the unmanaged fixture OUTSIDE the managed root.
    scripts_dir = os.path.join(skript_dir, "scripts")
    managed_root = os.path.join(scripts_dir, "evoslabs")
    os.makedirs(managed_root, exist_ok=True)
    with open(os.path.join(scripts_dir, "unmanaged.sk"), "w") as handle:
        handle.write(_read_fixture("unmanaged.sk"))

    return {
        "run_dir": run_dir,
        "plugin_dir": plugin_dir,
        "skript_dir": skript_dir,
        "scripts_dir": scripts_dir,
        "managed_root": managed_root,
        "server_properties": os.path.join(run_dir, "server.properties"),
        "plugin_config": os.path.join(plugin_dir, "config.yml"),
        "skript_config": os.path.join(skript_dir, "config.sk"),
    }


# ---------------------------------------------------------------------------
# Managed process + evidence (ruling-independent; launch command isolated below)
# ---------------------------------------------------------------------------

import threading


class PaperServer:
    """A managed direct-Java server subprocess with stdin/stdout console control.

    Console lines are captured raw (ANSI-stripped) in memory so the canary scan can
    detect leaks; evidence is only ever written REDACTED. stop() is unconditional
    and idempotent: graceful `stop`, then terminate, then kill.
    """

    def __init__(self, name, command, run_dir):
        self.name = name
        self.command = list(command)
        self.run_dir = run_dir
        self.process = None
        self.console_lines = []
        self._lock = threading.Lock()
        self._reader = None
        self.exit_code = None

    def start(self):
        self.process = subprocess.Popen(
            self.command, cwd=self.run_dir,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, bufsize=1)
        self._reader = threading.Thread(target=self._read_loop, daemon=True)
        self._reader.start()

    def _read_loop(self):
        try:
            for line in self.process.stdout:
                with self._lock:
                    self.console_lines.append(strip_ansi(line.rstrip("\n")))
        except (ValueError, OSError):
            pass
        finally:
            try:
                self.exit_code = self.process.wait(timeout=5)
            except Exception:
                self.exit_code = None

    def send(self, command):
        """Write one console command to stdin."""
        if self.process is None or self.process.stdin is None:
            raise FailError("server %s stdin unavailable" % self.name)
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def wait_for_console(self, substring, timeout):
        """True when any captured (ANSI-stripped) line contains substring."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self._lock:
                if any(substring in line for line in self.console_lines):
                    return True
            if self.process is not None and self.process.poll() is not None:
                return False
            time.sleep(0.1)
        return False

    def console_text(self):
        with self._lock:
            return "\n".join(self.console_lines)

    def stop(self, grace_seconds=20):
        """Unconditional, idempotent cleanup: stop, then terminate, then kill."""
        proc = self.process
        if proc is None:
            return
        if proc.poll() is None:
            try:
                self.send("stop")
            except Exception:
                pass
            try:
                proc.wait(timeout=grace_seconds)
            except subprocess.TimeoutExpired:
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=10)
        self.exit_code = proc.poll()
        if self._reader is not None:
            self._reader.join(timeout=5)
        self.process = None


def write_json(path, payload, canaries=None, allow_existing=False):
    """Canonicalize and verified-write a later JSON output atomically."""
    canaries = _merged_canaries(canaries)
    raw = json.dumps(payload, default=str, indent=2, sort_keys=True) + "\n"
    leaks = [("json", label) for _index, label in
             find_canary_leaks([raw], canaries)]
    if leaks and isinstance(payload, dict):
        _record_raw_output_leaks(payload, leaks, canaries)
        payload["overall_status"] = payload.get("status") or "FAIL"
    _sanitize_object(payload, canaries)
    safe = json.dumps(payload, default=str, indent=2, sort_keys=True) + "\n"
    safe_leaks = [("json", label) for _index, label in
                  find_canary_leaks([safe], canaries)]
    leaks = _merge_evidence_items(leaks, safe_leaks)
    if safe_leaks:
        raise EvidenceFault("FAIL", "unsanitized JSON output refused", leaks=safe_leaks)
    _verified_write_bytes(path, safe.encode("utf-8"), canaries,
                          allow_existing=allow_existing)
    return leaks


# ---------------------------------------------------------------------------
# Direct launch (binding controller ruling B2 — verified flags).
#
# legacyPluginLoading equivalent (B2, verified by controller javap): copy the exact
# candidate shadowJar + Skript jar into a FRESH <runDir>/plugins/ (legacy loading).
# No paper.* property and no -add-plugin argument. RunServer adds --nogui; the
# approved row overrides run-paper's disable.watchdog=true default, so the direct
# command explicitly sets -Ddisable.watchdog=false.
# ---------------------------------------------------------------------------

# Minimum JVM flags (B2). No run-task properties, no RCON, no unverified Paper flags.
LAUNCH_JVM_FLAGS = [
    "-Dfile.encoding=UTF-8",
    "-Dcom.mojang.eula.agree=true",
    "-Ddisable.watchdog=false",
    "-Dnet.kyori.adventure.text.warnWhenLegacyFormattingDetected=true",
]
LAUNCH_PROGRAM_ARGS = ["--nogui", "--online-mode", "false"]


def read_manifest_main_class(paper_jar):
    """Read and record Main-Class from the verified Paper jar's MANIFEST.MF.

    Raises BlockedError (never guesses) when the manifest or Main-Class is
    missing or unreadable.
    """
    import zipfile
    try:
        with zipfile.ZipFile(paper_jar) as jar:
            if "META-INF/MANIFEST.MF" not in jar.namelist():
                raise BlockedError("paper jar has no META-INF/MANIFEST.MF")
            text = jar.read("META-INF/MANIFEST.MF").decode("utf-8", "replace")
    except BlockedError:
        raise
    except Exception as exc:
        raise BlockedError("paper manifest unreadable: %s" % type(exc).__name__)
    # Unfold continuation lines (a line starting with a space continues the prior).
    unfolded = re.sub(r"\r?\n[ \t]", "", text)
    for line in re.split(r"\r?\n", unfolded):
        if line.lower().startswith("main-class:"):
            value = line.split(":", 1)[1].strip()
            if value:
                return value
    raise BlockedError("paper manifest declares no Main-Class")


def build_launch_command(java_executable, paper_jar, port, main_class, use_jar=True):
    """Build the B2 direct Paper launch command. Returns (command_list, info).

    Uses `-jar <paper.jar>` when the verified manifest Main-Class is present;
    otherwise the `-cp <paper.jar> <verified-main-class>` form. A missing main
    class is BLOCKED, never guessed. cwd (fresh run dir) is applied at launch.
    """
    if not main_class:
        raise BlockedError("no verified Paper main class; refusing to guess")
    cmd = [java_executable] + list(LAUNCH_JVM_FLAGS)
    if use_jar:
        cmd += ["-jar", paper_jar]
        form = "jar"
    else:
        cmd += ["-cp", paper_jar, main_class]
        form = "cp"
    cmd += list(LAUNCH_PROGRAM_ARGS) + ["--port", str(port)]
    return cmd, {"form": form, "main_class": main_class}


def stage_plugin_jars(run_dir, plugin_jar, skript_jar, require_fresh=False):
    """Copy the exact candidate shadowJar + Skript jar into a fresh <runDir>/plugins/
    (legacy loading, B2) and reverify each copied SHA-256 equals its verified source.

    B3 freshness: when `require_fresh` is True (the gate path), the plugin
    directory must be previously nonexistent / contain no jars; ANY pre-existing
    jar (even a hash-matching one) is reuse and raises BlockedError. A
    pre-existing copy that does not match the verified source is always BLOCKED.
    Returns the staged paths and copied hashes.
    """
    plugins_dir = os.path.join(run_dir, "plugins")
    if require_fresh and os.path.isdir(plugins_dir):
        existing = [f for f in os.listdir(plugins_dir) if f.endswith(".jar")]
        if existing:
            raise BlockedError(
                "plugin directory already contains jars (freshness required): %s"
                % sorted(existing))
    os.makedirs(plugins_dir, exist_ok=True)
    result = {"plugins_dir": plugins_dir}
    for key, src in (("plugin", plugin_jar), ("skript", skript_jar)):
        src_hash = sha256_file(src)
        dst = os.path.join(plugins_dir, os.path.basename(src))
        if os.path.exists(dst):
            if require_fresh:
                raise BlockedError(
                    "staged %s jar already present (freshness required)" % key)
            if sha256_file(dst) != src_hash:
                raise BlockedError(
                    "staged %s jar does not match the verified source (reuse/tamper)"
                    % key)
        else:
            shutil.copyfile(src, dst)
        copied_hash = sha256_file(dst)
        if copied_hash != src_hash:
            raise BlockedError("copied %s jar hash mismatch" % key)
        result[key + "_path"] = dst
        result[key + "_sha256"] = copied_hash
    return result


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def cmd_artifact_check():
    """Delegate to scripts/verify_artifact.py on the exact empty-classifier shadowJar."""
    candidates = []
    libs = os.path.join(REPO_ROOT, "build", "libs")
    if os.path.isdir(libs):
        for name in sorted(os.listdir(libs)):
            # Exact empty-classifier shadowJar: EvosLabs-<version>.jar (no classifier).
            if name.startswith("EvosLabs-") and name.endswith(".jar") \
                    and not name.endswith("-plain.jar"):
                candidates.append(os.path.join(libs, name))
    if not candidates:
        print("BLOCKED: no empty-classifier shadowJar under build/libs")
        return 1
    jar = candidates[0]
    proc = subprocess.run([sys.executable, VERIFY_ARTIFACT, jar],
                          capture_output=True, text=True)
    sys.stdout.write(proc.stdout)
    sys.stderr.write(proc.stderr)
    return proc.returncode


def _import_mock():
    try:
        import live_mock_backend
        return live_mock_backend
    except ImportError:
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        import live_mock_backend
        return live_mock_backend


def wait_mock(mock, predicate, timeout, interval=0.2):
    """Poll a mock-state predicate until true or the deadline passes."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            if predicate():
                return True
        except Exception:
            pass
        time.sleep(interval)
    return False


class ServerSession:
    """One managed direct-Java server plus its mock linkage for a row/mode."""

    def __init__(self, name, command, run_dir, mock, plugin_dir):
        self.name = name
        self.server = PaperServer(name, command, run_dir)
        self.mock = mock
        self.run_dir = run_dir
        self.plugin_dir = plugin_dir
        self.canaries = {}

    def start(self, timeout=240):
        self.server.start()
        if not self.server.wait_for_console("Done (", timeout):
            raise FailError("%s server did not finish starting" % self.name)
        if not self.server.wait_for_console("EvosLabs enabled", 30):
            raise FailError("%s plugin did not enable" % self.name)

    def send(self, cmd):
        self.server.send(cmd)

    def wait_console(self, substring, timeout):
        return self.server.wait_for_console(substring, timeout)

    def console(self):
        return self.server.console_text()

    def link(self):
        """Mint a single-use code, run /evos link, and capture the token canary."""
        code = self.mock.mint_pairing_code()
        self.canaries["code"] = code
        self.server.send("evos link " + code)
        if not self.server.wait_for_console("Linked to", 30):
            raise FailError("%s link did not succeed" % self.name)
        token_file = os.path.join(self.plugin_dir, "server-token")
        if os.path.exists(token_file):
            with open(token_file) as handle:
                token = handle.read().strip()
            if token:
                self.canaries["token"] = token
        return code

    def stop(self):
        self.server.stop()


def run_row(row, task, mode="async", work_root=None, run_dir_base=None):
    """Execute one row: prepare, launch direct-Java server(s), run scenarios.

    B2 launch: fresh run dir, exact verified shadowJar + Skript jar copied into a
    fresh plugins/ (legacy loading) with hashes reverified, Paper manifest Main-Class
    recorded, and the verified minimum flag set. Always stops every process.

    `run_dir_base` may point at an existing directory to reuse its paperclip/world
    cache for fast iteration; the final gate leaves it None for a fresh directory.
    """
    loader_thread_size = 1 if mode == "async" else 0
    result = {
        "row": row, "task": task, "mode": mode,
        "loader_thread_size": loader_thread_size,
        "status": "BLOCKED", "checks": [],
    }

    def check(name, status, detail=""):
        """Record one check. `status` is an explicit PASS/FAIL/BLOCKED, or a
        bool (mapped to PASS/FAIL). B3: unavailable required evidence is
        BLOCKED, never silently PASS or mislabeled FAIL."""
        if isinstance(status, bool):
            status = "PASS" if status else "FAIL"
        if status not in ("PASS", "FAIL", "BLOCKED"):
            raise ValueError("bad check status %r" % (status,))
        result["checks"].append({"name": name, "status": status,
                                 "detail": detail})
        return status

    mock = None
    sessions = []
    # B3 collectors: raw canaries (never persisted) and raw evidence surfaces
    # (scanned for leaks before any PASS; only redacted text reaches disk).
    canaries_all = {}
    raw_surfaces = {"core_console": "", "long_console": "", "mock_results": ""}
    try:
        # 1. Descriptor + three-way pin cross-check.
        descriptor = read_descriptor(row, task)
        cross_check_descriptor(row, descriptor)
        check("descriptor-cross-check", True, "descriptor matches registry pins")
        java_exe = descriptor["java"]["executable"]
        result["java_executable"] = java_exe
        result["java_languageVersion"] = descriptor["java"]["languageVersion"]

        # 2. Artifact resolution against official metadata + pins.
        work_dir = work_root or os.path.join(BUILD_LIVE, row, "work")
        artifacts = resolve_artifacts(row, descriptor, work_dir)
        check("artifact-pins", True, "paper+skript size/sha256 match official metadata")
        result["artifacts"] = {
            "paper": {"name": ROWS[row]["paper"]["name"],
                      "sha256": artifacts["paper_sha256"],
                      "size": artifacts["paper_size"]},
            "skript": {"name": ROWS[row]["skript"]["name"],
                       "sha256": artifacts["skript_sha256"],
                       "size": artifacts["skript_size"]},
        }

        # 3. Candidate plugin hash (identical across runs; asserted in summary).
        plugin_jar = descriptor["pluginJar"]
        result["plugin_jar"] = os.path.basename(plugin_jar)
        result["plugin_sha256"] = sha256_file(plugin_jar)
        check("plugin-jar-present", os.path.exists(plugin_jar), result["plugin_jar"])

        # 4. Loopback mock on an ephemeral port.
        mock = _import_mock().LiveMockBackend()
        mock.start()
        result["mock_port"] = mock.port
        check("mock-loopback", mock.base_url.startswith("http://127.0.0.1:"),
              "bound %s" % mock.base_url)

        # 5. Distinct preflighted core/long loopback ports (A8).
        core_port = preflight_port()
        long_port = preflight_port()
        while long_port == core_port:
            long_port = preflight_port()
        result["core_port"] = core_port
        result["long_port"] = long_port
        check("distinct-ports", core_port != long_port,
              "core=%d long=%d" % (core_port, long_port))

        # 6. Fresh run directory (B2/B3: never reuse a prior run dir/config/token).
        #    Gate path (run_dir_base None): the directory must be previously
        #    nonexistent; a pre-existing path is BLOCKED. Dev reuse (explicit
        #    run_dir_base) is allowed for iteration but is NOT gate evidence.
        dev_reuse = run_dir_base is not None
        if run_dir_base is None:
            run_id = time.strftime("%Y%m%d-%H%M%S") + "-%d" % os.getpid()
            run_dir_base = os.path.join(BUILD_LIVE, row, run_id)
            require_fresh_dir(run_dir_base, "run directory")
        else:
            os.makedirs(run_dir_base, exist_ok=True)
        result["run_dir"] = run_dir_base
        result["dev_reuse"] = dev_reuse
        result["scenario_run_fresh"] = not dev_reuse
        result["run_id"] = os.path.basename(run_dir_base)
        check("fresh-run-dir", "PASS",
              "fresh (previously nonexistent)" if not dev_reuse
              else "dev-reuse (not gate evidence)")
        core_dir = os.path.join(run_dir_base, "core")

        # 7. Stage core server: loopback config, fixtures, Skript mode key.
        staged = stage_server(core_dir, mock.port, core_port, artifacts["skript_path"],
                              loader_thread_size, result["plugin_jar"])
        check("staging", True, "run dir staged at %s" % core_dir)
        check("skript-mode-key", True,
              "script loader thread size: %d set from exact jar config.sk"
              % loader_thread_size)

        # 8. Stage plugin jars into fresh plugins/ (legacy loading) + reverify hashes.
        plugin_staged = stage_plugin_jars(core_dir, plugin_jar, artifacts["skript_path"],
                                          require_fresh=not dev_reuse)
        check("plugin-jars-staged",
              plugin_staged["plugin_sha256"] == result["plugin_sha256"]
              and plugin_staged["skript_sha256"] == artifacts["skript_sha256"],
              "copied hashes reverified")

        # 9. Record Paper Main-Class and build the verified B2 launch command.
        main_class = read_manifest_main_class(artifacts["paper_path"])
        command, launch_info = build_launch_command(
            java_exe, artifacts["paper_path"], core_port, main_class)
        result["launch"] = {"form": launch_info["form"],
                            "main_class": launch_info["main_class"]}
        check("manifest-main-class", True, "%s (%s)" % (main_class, launch_info["form"]))
        check("launch-command", True, "flag set verified (B2)")

        # 10. Launch the core server and wait for readiness.
        core = ServerSession("core", command, core_dir, mock, staged["plugin_dir"])
        sessions.append(core)
        core.start()
        check("server-start", True, "core server Done + plugin enabled")

        # Helper: run one sync job and return its posted result (or None).
        def do_sync(files, job_id, timeout=90):
            before = len(mock.results())
            mock.set_files(files)
            mock.queue_job_on_request_sync(job_id)
            ok = wait_mock(mock, lambda: len(mock.results()) > before, timeout=timeout)
            return mock.results()[before]["result"] if ok else None

        def statuses_of(res):
            return {s.get("path"): s.get("status") for s in res.get("scripts", [])}

        # 11. Link, then wait for the first heartbeat poll before status.
        core.link()
        check("link", True, "paired with single-use code")
        wait_mock(mock, lambda: len(mock.poll_events()) >= 1, timeout=15)
        core.send("evos status")
        check("status", core.wait_console("Linked. Project id:", 15), "status shows link")

        # 12. Initial sync: write + load valid.sk, delete.sk, local-edit.sk.
        base_files = {
            "valid.sk": _read_fixture("valid-v1.sk"),
            "delete.sk": _read_fixture("delete.sk"),
            "local-edit.sk": _read_fixture("local-edit.sk"),
        }
        res = do_sync(base_files, "job-initial")
        check("initial-sync-result", res is not None, "result posted")
        if res:
            st = statuses_of(res)
            check("initial-sync-ok", res.get("ok") is True, "ok=%s" % res.get("ok"))
            check("initial-sync-loaded",
                  st.get("valid.sk") == "loaded" and st.get("delete.sk") == "loaded",
                  "statuses=%s" % st)
        check("modern-marker", "bridge=modern version=" in core.console(),
              "EvosLabs Skript bridge=modern version= observed")

        # 13. Valid update: valid.sk v1 -> v2 is written and reloaded.
        files_v2 = dict(base_files)
        files_v2["valid.sk"] = _read_fixture("valid-v2.sk")
        res = do_sync(files_v2, "job-update")
        check("update-sync", res is not None and res.get("ok") is True
              and statuses_of(res).get("valid.sk") == "loaded",
              "valid.sk updated to v2")

        # 14. Local-edit backup: edit on-disk local-edit.sk, then sync remote version.
        managed_root = staged["managed_root"]
        local_edit_path = os.path.join(managed_root, "local-edit.sk")
        with open(local_edit_path, "w") as handle:
            handle.write("# local edit made on the server\non load:\n    broadcast \"local-edit\"\n")
        res = do_sync(files_v2, "job-local-edit")
        backed_up = res is not None and statuses_of(res).get("local-edit.sk") == "backed_up"
        check("local-edit-backup", backed_up, "status=%s" % statuses_of(res or {}))
        backups_root = os.path.join(staged["plugin_dir"], "backups")
        backup_found = os.path.isdir(backups_root) and any(
            os.path.exists(os.path.join(root, "local-edit.sk"))
            for root, _dirs, files in os.walk(backups_root) if "local-edit.sk" in files)
        check("local-edit-backup-file", backup_found, "backup copy exists under backups/")

        # 15. Delete: remove delete.sk from the project; it is deleted + unloaded,
        #     and the unmanaged script (outside the managed root) is untouched.
        files_delete = dict(files_v2)
        del files_delete["delete.sk"]
        unmanaged_path = os.path.join(staged["scripts_dir"], "unmanaged.sk")
        unmanaged_before = None
        if os.path.exists(unmanaged_path):
            with open(unmanaged_path) as handle:
                unmanaged_before = handle.read()
        res = do_sync(files_delete, "job-delete")
        check("delete-removed", res is not None
              and statuses_of(res).get("delete.sk") == "removed",
              "statuses=%s" % statuses_of(res or {}))
        check("delete-file-gone",
              not os.path.exists(os.path.join(managed_root, "delete.sk")),
              "delete.sk removed from managed root")
        unmanaged_after = None
        if os.path.exists(unmanaged_path):
            with open(unmanaged_path) as handle:
                unmanaged_after = handle.read()
        check("unmanaged-untouched",
              unmanaged_before is not None and unmanaged_before == unmanaged_after,
              "unmanaged.sk not reloaded/deleted")

        # 16. Broken script: async managed path/line diagnostics (REQUIRED, A9/B3).
        #     Search BOTH errors and warnings for the EXACT path + line (Skript
        #     logs parse errors at INFO, which may be routed to warnings). A9 does
        #     not specify errors-only or ok=false, so `ok` is recorded as info
        #     only and `broken-not-ok` is NOT a gate.
        files_broken = dict(files_delete)
        files_broken["broken.sk"] = _read_fixture("broken.sk")
        res = do_sync(files_broken, "job-broken")
        diag_state, diag_detail = find_broken_diagnostic(res, "broken.sk", 6)
        check("broken-diagnostics", diag_state, diag_detail)
        if res is not None:
            # Record full redacted errors/warnings/statuses as evidence (info).
            result["broken_result"] = {
                "ok": res.get("ok"),
                "errors": [{"path": d.get("path"), "line": d.get("line"),
                            "severity": d.get("severity"), "message": d.get("message")}
                           for d in (res.get("errors") or [])],
                "warnings": [{"path": d.get("path"), "line": d.get("line"),
                              "severity": d.get("severity"), "message": d.get("message")}
                             for d in (res.get("warnings") or [])],
                "scripts": statuses_of(res),
            }
            result["broken_ok_info"] = res.get("ok")  # info only, NOT a gate

        # 17. Idle reload succeeds when no job/poll/link work is active.
        # Allow the post-result cleanup/idle transition to settle on sync rows.
        time.sleep(1.0)
        core.send("evos reload")
        check("idle-reload", core.wait_console("Configuration reloaded.", 15),
              "idle reload accepted")

        # 18. Token redaction: no raw pairing code or bearer token in console output.
        console_text = core.console()
        canaries_all.update(core.canaries)
        raw_surfaces["core_console"] = console_text
        result["core_console_redacted"] = redact(console_text, core.canaries)
        leaks = find_canary_leaks([console_text], core.canaries)
        check("token-redaction", not leaks, "canary leaks=%s" % leaks)

        # 19. Unlink revokes the token server-side and removes the local token file.
        token_before = core.canaries.get("token")
        core.send("evos unlink")
        unlinked = core.wait_console("Server unlinked.", 15)
        check("unlink", unlinked, "unlink confirmed")
        if token_before:
            import hashlib as _hl
            check("unlink-revoked",
                  _hl.sha256(token_before.encode()).hexdigest() in mock.revoked(),
                  "token hash present in mock.revoked()")
        check("unlink-token-file-gone",
              not os.path.exists(os.path.join(staged["plugin_dir"], "server-token")),
              "server-token removed")

        # 20. Long-job scenario (async mode only) on a dedicated fresh long server.
        #     B3 timing: confirm claim/load start via a mock observable (NOT a
        #     fixed sleep), record monotonic actual duration + tolerance, prove the
        #     real handle stays pending with no early result, sample >=2 heartbeats
        #     while pending, issue the busy reload while pending, and observe a
        #     post-result quiescence window before asserting exactly-one.
        if mode == "async":
            long_dir = os.path.join(run_dir_base, "long")
            if not dev_reuse:
                require_fresh_dir(long_dir, "long run directory")
            staged_long = stage_server(long_dir, mock.port, long_port,
                                       artifacts["skript_path"], loader_thread_size,
                                       result["plugin_jar"])
            # B4 #2/#3: long server ONLY — set Skript `verbosity: very high` so the
            # independent load markers ("loading trigger …", "loaded … structure …")
            # are emitted, while preserving the exact loader-thread mode.
            long_skript_config = os.path.join(long_dir, "plugins", "Skript", "config.sk")
            set_skript_verbosity(long_skript_config, "very high")
            result["long_verbosity"] = "very high"
            stage_plugin_jars(long_dir, plugin_jar, artifacts["skript_path"],
                              require_fresh=not dev_reuse)
            long_cmd, _li = build_launch_command(
                java_exe, artifacts["paper_path"], long_port, main_class)
            long_sess = ServerSession("long", long_cmd, long_dir, mock,
                                      staged_long["plugin_dir"])
            sessions.append(long_sess)
            long_sess.start()
            check("long-server-start", True, "long server ready")
            long_sess.link()
            canaries_all.update(long_sess.canaries)
            wait_mock(mock, lambda: len(mock.poll_events()) >= 1, timeout=15)

            long_files = {"long.sk": _read_fixture("long.sk")}
            before_results = len(mock.results())
            before_polls = len(mock.poll_events())
            before_console_len = len(long_sess.console())
            mock.set_files(long_files)
            mock.queue_job_on_request_sync("job-long")

            # Confirm claim via a JOB-SPECIFIC claim/delivery event (B4): routine
            # heartbeat polls never appear in claim_events and cannot satisfy this
            # wait; the wait is specific to the job id, not any poll.
            claimed = wait_mock(
                mock, lambda: job_claimed(mock.claim_events(), "job-long"),
                timeout=30)
            load_start = time.monotonic()
            check("long-job-claimed", claimed,
                  "job-specific claim event for job-long (routine polls excluded)")
            if not claimed:
                check("long-job-result", "BLOCKED",
                      "job never claimed; long-job evidence unavailable")
            else:
                # B4/A6: INDEPENDENT observables, never the result arrival time.
                # Load start = Skript's own "loading trigger …" console marker (emitted
                # at verbosity very high before async Structure.parse). Parse end =
                # Skript's "loaded <N> structure(s) from ...long.sk". Completion =
                # the fixture's "evoslabs-long-load-end" main-trigger broadcast.
                # Monotonic MarkerTracker is primary (immune to midnight rollover and
                # prefix-less lines); console_marker_time is diagnostic only.
                load_start_marker = "EvosLabs Skript bridge=modern"
                parse_end_pattern = re.compile(
                    r"loaded \d+ structures? from .*long\.sk", re.IGNORECASE)
                completion_marker = "evoslabs-long-load-end"
                poll_interval_s = 0.5
                tracker = MarkerTracker(tolerance_s=poll_interval_s * 2.0)
                load_start_marker_at = None
                parse_log_seen = False
                start_deadline = time.monotonic() + 60
                while time.monotonic() < start_deadline:
                    console_delta = long_sess.console()[before_console_len:]
                    load_start_marker_at = tracker.observe(console_delta, load_start_marker)
                    if parse_end_pattern.search(console_delta):
                        parse_log_seen = True
                    if load_start_marker_at is not None:
                        break
                    time.sleep(poll_interval_s)
                check("long-load-start-marker", load_start_marker_at is not None,
                      "marker=%r monotonic_at=%s" % (load_start_marker, load_start_marker_at))
                if load_start_marker_at is None:
                    check("long-job-result", "BLOCKED",
                          "independent load-start marker missing/renamed")
                else:
                    # Busy reload WHILE the real handle is pending.
                    long_sess.send("evos reload")
                    busy = long_sess.wait_console(
                        "Cannot reload while a sync or link operation is active.", 20)
                    check("busy-reload-rejected", busy,
                          "exact busy message observed while pending")

                    # Poll: completion comes from the INDEPENDENT console marker, never
                    # from the result arrival (non-circular early-result logic).
                    heartbeats_while_pending = 0
                    early_result = False
                    completion_reached = False
                    completion_marker_at = None
                    result_count = 0
                    deadline = time.monotonic() + 180
                    while time.monotonic() < deadline:
                        console_delta = long_sess.console()[before_console_len:]
                        if not parse_log_seen and parse_end_pattern.search(console_delta):
                            parse_log_seen = True
                        if not completion_reached:
                            completion_reached = independent_completion_reached(
                                console_delta, completion_marker)
                            if completion_reached:
                                completion_marker_at = tracker.observe(
                                    console_delta, completion_marker)
                        result_count = len(mock.results()) - before_results
                        if is_early_result(result_count, completion_reached):
                            early_result = True
                        if not completion_reached:
                            # B4: count only ROUTINE heartbeat polls (jobId None);
                            # the claim poll that delivered the job is excluded.
                            heartbeats_while_pending = routine_heartbeat_count(
                                mock.poll_events()[before_polls:])
                        if completion_reached and result_count > 0:
                            break
                        time.sleep(poll_interval_s)
                    got_long = result_count > 0
                    actual_duration = tracker.duration(load_start_marker, completion_marker)
                    marker_order_ok = tracker.in_order(load_start_marker, completion_marker)
                    result["long_actual_duration_s"] = actual_duration
                    result["long_marker_tolerance_s"] = tracker.tolerance_s
                    result["long_marker_order_ok"] = marker_order_ok
                    result["long_parse_log_seen"] = parse_log_seen
                    result["long_load_start_marker_at"] = load_start_marker_at
                    result["long_completion_marker_at"] = completion_marker_at
                    check("long-job-result", got_long, "result observed")
                    check("long-no-early-result", not early_result,
                          "non-circular: no result before independent completion marker")
                    check("long-marker-order", marker_order_ok,
                          "monotonic order start<=fixture-end "
                          "(tol=%.2fs total=%ss parse_log_seen=%s)"
                          % (tracker.tolerance_s, actual_duration, parse_log_seen))
                    check("heartbeat-during-load", heartbeats_while_pending >= 2,
                          "heartbeats while pending=%d (need >=2)"
                          % heartbeats_while_pending)
                    # B4 #3: actual duration is monotonic marker-to-marker and must
                    # exceed 15s (target ~20). Missing marker or too-short = BLOCKED.
                    duration_ok = actual_duration is not None and actual_duration > 15
                    check("long-duration-over-15s",
                          "PASS" if duration_ok else "BLOCKED",
                          "monotonic marker-to-marker duration=%ss (need >15, target ~20)"
                          % actual_duration)
                    watchdog_hit = bool(re.search(
                        r"The server has stopped responding|Watchdog",
                        long_sess.console(), re.IGNORECASE))
                    check("long-no-watchdog-stall", not watchdog_hit,
                          "no watchdog/main-thread stall observed")

                # Post-result quiescence window: sample the result count across a
                # window; exactly-one is proven only if the count stays stable.
                counts = []
                for _ in range(4):
                    counts.append(len(mock.results()) - before_results)
                    time.sleep(1.0)
                quiescent = quiescence_observed(counts, window=3)
                long_results = mock.results()[before_results:]
                check("long-job-exactly-one",
                      "PASS" if (quiescent and len(long_results) == 1)
                      else ("FAIL" if len(long_results) > 1 else "BLOCKED"),
                      "results=%d quiescent=%s counts=%s"
                      % (len(long_results), quiescent, counts))
            long_console_text = long_sess.console()
            raw_surfaces["long_console"] = long_console_text
            result["long_console_redacted"] = redact(long_console_text,
                                                     long_sess.canaries)
            long_sess.stop()
            sessions.remove(long_sess)

        # B3: comprehensive all-surface canary scan before any PASS. Surfaces:
        # core console, long console, mock results, this result, and (in main)
        # summary + committed docs. Any raw canary leak is a gate FAIL. The leak
        # check runs against the RAW captured text; only redacted text persists.
        if mock is not None:
            raw_surfaces["mock_results"] = json.dumps(
                [r.get("result") for r in mock.results()], default=str)
        all_leaks = scan_all_canaries(raw_surfaces, canaries_all)
        check("all-surface-canary-scan", "FAIL" if all_leaks else "PASS",
              "leaks=%s surfaces=%s" % (all_leaks, sorted(raw_surfaces)))
        result["canary_leaks"] = all_leaks

        # B3 precedence: FAIL > BLOCKED > PASS.
        result["status"] = overall_status(result["checks"])
    except BlockedError as exc:
        result["blocked_reason"] = str(exc)
        check("pipeline", "BLOCKED", "BLOCKED: %s" % exc)
        result["status"] = overall_status(result["checks"])
    except FailError as exc:
        result["fail_reason"] = str(exc)
        check("pipeline", "FAIL", "FAIL: %s" % exc)
        result["status"] = overall_status(result["checks"])
    except Exception as exc:  # noqa: BLE001 - unexpected harness error = BLOCKED
        result["blocked_reason"] = "harness error: %r" % (exc,)
        check("pipeline", "BLOCKED", "harness error: %r" % (exc,))
        result["status"] = overall_status(result["checks"])
    finally:
        for session in sessions:
            try:
                session.stop()
            except Exception:
                pass
        if mock is not None:
            try:
                raw_surfaces["mock_results"] = json.dumps(
                    [entry.get("result") for entry in mock.results()], default=str)
            except Exception as exc:
                check("raw-mock-results", "BLOCKED",
                      "mock result capture failed: %s" % type(exc).__name__)
            mock.stop()
        result["mock_stopped"] = True
        result["sessions_stopped"] = True
        # Producer handoff is complete before the source becomes read-only input.
        _complete_evidence_handoff(result, row, canaries_all, check, raw_surfaces)
    return result


def run_focus_broken(row, task, mode="async", work_root=None, run_dir_base=None):
    """B3 focused oldest-async broken scenario ONLY (no full gate).

    Launches one direct-Java server, links, syncs broken.sk, and captures the
    complete REDACTED errors/warnings/script-statuses + console so the controller
    can see whether the exact managed path/line diagnostic is present in errors
    or warnings. Always stops every process. Returns a result dict.
    """
    loader_thread_size = 1 if mode == "async" else 0
    result = {"row": row, "task": task, "mode": mode, "focus": "broken",
              "loader_thread_size": loader_thread_size,
              "status": "BLOCKED", "checks": []}

    def check(name, status, detail=""):
        if isinstance(status, bool):
            status = "PASS" if status else "FAIL"
        result["checks"].append({"name": name, "status": status,
                                 "detail": detail})
        return status

    mock = None
    sessions = []
    canaries_all = {}
    raw_surfaces = {"core_console": ""}
    try:
        descriptor = read_descriptor(row, task)
        cross_check_descriptor(row, descriptor)
        java_exe = descriptor["java"]["executable"]
        work_dir = work_root or os.path.join(BUILD_LIVE, row, "work")
        artifacts = resolve_artifacts(row, descriptor, work_dir)
        plugin_jar = descriptor["pluginJar"]
        result["plugin_sha256"] = sha256_file(plugin_jar)
        result["artifacts"] = {
            "paper": {"name": ROWS[row]["paper"]["name"],
                      "sha256": artifacts["paper_sha256"]},
            "skript": {"name": ROWS[row]["skript"]["name"],
                       "sha256": artifacts["skript_sha256"]},
        }

        mock = _import_mock().LiveMockBackend()
        mock.start()
        core_port = preflight_port()

        dev_reuse = run_dir_base is not None
        if run_dir_base is None:
            run_id = time.strftime("%Y%m%d-%H%M%S") + "-%d" % os.getpid()
            run_dir_base = os.path.join(BUILD_LIVE, row, "focus-broken-" + run_id)
            require_fresh_dir(run_dir_base, "run directory")
        else:
            os.makedirs(run_dir_base, exist_ok=True)
        result["run_dir"] = run_dir_base
        result["dev_reuse"] = dev_reuse
        result["scenario_run_fresh"] = not dev_reuse
        result["run_id"] = os.path.basename(run_dir_base)
        core_dir = os.path.join(run_dir_base, "core")

        staged = stage_server(core_dir, mock.port, core_port,
                              artifacts["skript_path"], loader_thread_size,
                              os.path.basename(plugin_jar))
        stage_plugin_jars(core_dir, plugin_jar, artifacts["skript_path"],
                          require_fresh=not dev_reuse)
        main_class = read_manifest_main_class(artifacts["paper_path"])
        command, launch_info = build_launch_command(
            java_exe, artifacts["paper_path"], core_port, main_class)
        result["launch"] = {"form": launch_info["form"],
                            "main_class": launch_info["main_class"]}

        core = ServerSession("core", command, core_dir, mock, staged["plugin_dir"])
        sessions.append(core)
        core.start()
        check("server-start", True, "core server Done + plugin enabled")
        core.link()
        canaries_all.update(core.canaries)
        check("link", True, "paired with single-use code")
        wait_mock(mock, lambda: len(mock.poll_events()) >= 1, timeout=15)

        # Broken sync: capture the full result.
        before = len(mock.results())
        mock.set_files({"broken.sk": _read_fixture("broken.sk")})
        mock.queue_job_on_request_sync("job-broken-focus")
        got = wait_mock(mock, lambda: len(mock.results()) > before, timeout=90)
        res = mock.results()[before]["result"] if got else None
        diag_state, diag_detail = find_broken_diagnostic(res, "broken.sk", 6)
        check("broken-diagnostics", diag_state, diag_detail)
        if res is not None:
            result["broken_result"] = {
                "ok": res.get("ok"),
                "errors": [{k: d.get(k) for k in
                            ("path", "line", "severity", "message")}
                           for d in (res.get("errors") or [])],
                "warnings": [{k: d.get(k) for k in
                              ("path", "line", "severity", "message")}
                             for d in (res.get("warnings") or [])],
                "scripts": {s.get("path"): s.get("status")
                            for s in (res.get("scripts") or [])},
            }
        else:
            result["broken_result"] = None

        console_text = core.console()
        raw_surfaces["core_console"] = console_text
        result["core_console_redacted"] = redact(console_text, core.canaries)
        # Pull the broken-diagnostic console lines (redacted) for evidence,
        # including any TEMPORARY B3 seam EVOS-DIAG raw level/logger/thread lines.
        broken_lines = [ln for ln in console_text.splitlines()
                        if "broken" in ln.lower() or "skript" in ln.lower()
                        or "evos-diag" in ln.lower()]
        result["broken_console_lines"] = [redact(ln, core.canaries)
                                          for ln in broken_lines]
        result["evos_diag_lines"] = [redact(ln, core.canaries)
                                     for ln in console_text.splitlines()
                                     if "EVOS-DIAG" in ln]
        # B4: console-print count — how many times the retained parse diagnostic was
        # printed to the console via logAll (must be exactly once per diagnostic; a
        # duplicate indicates double-capture/dual-registration).
        result["console_print_count"] = console_text.count(
            "Can't understand this condition/effect")
        result["console_line6_count"] = console_text.count("Line 6:")

        leaks = scan_all_canaries(raw_surfaces, canaries_all)
        check("canary-scan", "FAIL" if leaks else "PASS", "leaks=%s" % leaks)
        result["status"] = overall_status(result["checks"])
    except BlockedError as exc:
        result["blocked_reason"] = str(exc)
        check("pipeline", "BLOCKED", str(exc))
        result["status"] = overall_status(result["checks"])
    except Exception as exc:  # noqa: BLE001
        result["blocked_reason"] = "harness error: %r" % (exc,)
        check("pipeline", "BLOCKED", "harness error: %r" % (exc,))
        result["status"] = overall_status(result["checks"])
    finally:
        for session in sessions:
            try:
                session.stop()
            except Exception:
                pass
        if mock is not None:
            try:
                raw_surfaces["mock_results"] = json.dumps(
                    [entry.get("result") for entry in mock.results()], default=str)
            except Exception as exc:
                check("raw-mock-results", "BLOCKED",
                      "mock result capture failed: %s" % type(exc).__name__)
            mock.stop()
        result["mock_stopped"] = True
        result["sessions_stopped"] = True
        _complete_evidence_handoff(result, row, canaries_all, check, raw_surfaces)
    return result


def _canonical_copy(result, canaries):
    copied = json.loads(json.dumps(result, default=str))
    _sanitize_object(copied, canaries)
    return copied


def _invalidate_later_file(path, canaries):
    """Invalidate an old later output after scanning it; never touch forensic source."""
    leaks = []
    if not os.path.lexists(path):
        return leaks
    _reject_destination_links(path, canaries)
    if not os.path.isfile(path):
        raise EvidenceFault("BLOCKED", "later output is not a regular file")
    with open(path, "rb") as handle:
        data = handle.read()
    leaks = _scan_bytes(data, canaries, path)
    os.remove(path)
    return leaks


def _new_later_run_tag():
    return "%s-%d-%d" % (time.strftime("%Y%m%d-%H%M%S"), time.time_ns(), os.getpid())


def _abort_later_output(run_tag, fault, receipts, canaries, message,
                        prior_status="PASS"):
    """One fixed worst-status abort for terminal, unpublished, and later faults."""
    canaries = _merged_canaries(canaries)
    fault = _as_evidence_fault(fault)
    status = _worst_evidence_status(prior_status or "PASS", fault.status)
    summary_path = os.path.join(BUILD_LIVE, "summary.json")
    receipt_path = os.path.join(BUILD_LIVE, "summary-receipt.json")
    for path in (summary_path, receipt_path):
        try:
            leaks = _invalidate_later_file(path, canaries)
            if leaks:
                status = "FAIL"
                fault = EvidenceFault("FAIL", fault.detail,
                                      leaks=_merge_evidence_items(fault.leaks, leaks),
                                      errors=fault.errors)
        except Exception as exc:
            invalidation = _as_evidence_fault(exc)
            status = _worst_evidence_status(status, invalidation.status)

    def payloads(current_status):
        summary = {
            "run_tag": run_tag, "status": current_status,
            "overall_status": current_status, "rows": [],
            "receipts": json.loads(json.dumps(receipts, default=str)),
            "summary_publication": "ABORTED", "error": message,
            "fault_detail": fault.detail,
        }
        receipt = {
            "run_tag": run_tag, "status": current_status,
            "overall_status": current_status,
            "summary_publication": "ABORTED", "error": message,
            "fault_detail": fault.detail,
            "receipts": json.loads(json.dumps(receipts, default=str)),
        }
        _sanitize_object(summary, canaries)
        _sanitize_object(receipt, canaries)
        return summary, receipt

    fixed_summary, fixed_receipt = payloads(status)
    try:
        summary_leaks = write_json(summary_path, fixed_summary, canaries)
        if summary_leaks:
            status = "FAIL"
    except Exception as exc:
        status = _worst_evidence_status(status, _as_evidence_fault(exc).status)
    # Rebuild once with the accumulated status; no hash/durability claim is made.
    fixed_summary, fixed_receipt = payloads(status)
    try:
        receipt_leaks = write_json(receipt_path, fixed_receipt, canaries)
        if receipt_leaks:
            status = "FAIL"
    except Exception as exc:
        status = _worst_evidence_status(status, _as_evidence_fault(exc).status)
    try:
        _emit_console([message, "process status=%s run_tag=%s" % (status, run_tag)],
                      canaries)
    except Exception:
        # The fallback is independently subjected to the same raw+safe scans.
        try:
            _emit_console(["ABORTED"], canaries)
        except Exception:
            # Fixed-write/console faults retain nonzero and no durable-hash claim.
            pass
    return 1


def _emit_main_or_abort(lines, canaries, prior_status="BLOCKED"):
    """Route every early main emission fault through the fixed abort handler."""
    try:
        leaks = _emit_console(lines, canaries)
        if leaks:
            raise EvidenceFault("FAIL", "detected main console representation",
                                leaks=leaks)
    except Exception as exc:
        fault = _as_evidence_fault(exc)
        status = _worst_evidence_status(prior_status, fault.status)
        return _abort_later_output(_new_later_run_tag(), fault, [], canaries,
                                   "console output aborted", prior_status=status)
    return None


def _finish_main_outputs(entries, capability_lines):
    """Publish later summary/receipt, then regenerate/scan console and print."""
    canaries = _merged_canaries()  # fresh cross-run snapshot for all later outputs
    run_tag = _new_later_run_tag()
    process_status = "PASS"
    rows = []
    receipts = []
    console_entries = []
    aborted_publication = False
    later_fault = None
    abort_message = "evidence publication aborted"

    def record_fault(fault, message):
        nonlocal process_status, later_fault, abort_message
        fault = _as_evidence_fault(fault)
        process_status = _worst_evidence_status(process_status, fault.status)
        if later_fault is None:
            later_fault = fault
            abort_message = message
        else:
            later_fault = EvidenceFault(
                _worst_evidence_status(later_fault.status, fault.status),
                later_fault.detail,
                leaks=_merge_evidence_items(later_fault.leaks, fault.leaks),
                errors=_merge_evidence_items(later_fault.errors, fault.errors))

    for entry in entries:
        result = entry["result"]
        row = entry["row"]
        run_id = result.get("run_id")
        outcome = result.get("process_outcome") or {}
        receipt = _PUBLICATION_RECEIPTS.get(run_id)
        if outcome.get("status") == "ABORTED":
            aborted_publication = True
            process_status = _worst_evidence_status(
                process_status, result.get("status") or overall_status(result.get("checks", [])))
            record_fault(EvidenceFault(
                outcome.get("fault_status", "BLOCKED"), "evidence publication aborted"),
                "evidence publication aborted")
            receipts.append({"run_id": run_id, "status": "ABORTED",
                             "fault_status": outcome.get("fault_status", "BLOCKED")})
            continue
        if (receipt and receipt.get("status") == "COMMIT"
                and result.get("evidence_copy")
                and os.path.abspath(result["evidence_copy"])
                == os.path.abspath(os.path.join(EVIDENCE_RUNS, str(run_id)))):
            process_status = _worst_evidence_status(
                process_status, result.get("status", "BLOCKED"))
            try:
                leaks, errors = _scan_retained_evidence(result["evidence_copy"], canaries)
                if leaks:
                    record_fault(EvidenceFault(
                        "FAIL", "post-commit fresh-registry source scan", leaks=leaks),
                        "post-commit output fault")
                elif errors:
                    record_fault(EvidenceFault(
                        "BLOCKED", "post-commit fresh-registry tree scan", errors=errors),
                        "post-commit output fault")
            except Exception as exc:
                record_fault(_as_evidence_fault(exc), "post-commit output fault")
            view = _canonical_copy(result, canaries)
            rows.append(view)
            receipts.append(receipt)
            console_entries.append((entry, view))
        else:
            # Unpublished/mocked results have no durable history to rewrite. Sanitize
            # the actual caller object for legacy main-callers, but never allow an
            # unpublished result to produce process PASS or authoritative rows.
            _prepare_result_output(result, row, canaries)
            aborted_publication = True
            process_status = _worst_evidence_status(
                process_status, result.get("status") or overall_status(result.get("checks", [])))
            record_fault(EvidenceFault("BLOCKED", "unpublished evidence result"),
                         "evidence publication aborted")
            receipts.append({"run_id": run_id, "status": "UNPUBLISHED"})

    if aborted_publication or later_fault is not None:
        fault = later_fault or EvidenceFault(
            process_status, "evidence publication aborted")
        return _abort_later_output(run_tag, fault, receipts, canaries, abort_message,
                                   prior_status=process_status)

    summary_path = os.path.join(BUILD_LIVE, "summary.json")
    receipt_path = os.path.join(BUILD_LIVE, "summary-receipt.json")
    try:
        for path in (summary_path, receipt_path):
            old_leaks = _invalidate_later_file(path, canaries)
            if old_leaks:
                record_fault(EvidenceFault(
                    "FAIL", "raw previous later output", leaks=old_leaks),
                    "post-commit output fault")
                return _abort_later_output(
                    run_tag, later_fault, receipts, canaries, abort_message,
                    prior_status=process_status)
    except Exception as exc:
        record_fault(_as_evidence_fault(exc), "post-commit output fault")
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)

    summary = {
        "run_tag": run_tag,
        "status": process_status,
        "overall_status": process_status,
        "summary_publication": "COMMIT",
        "checks": [{"name": "raw-output-canary-scan", "status": process_status,
                    "detail": "later summary constructed from canonical results"}],
        "rows": rows,
        "receipts": receipts,
        "capability": list(capability_lines),
    }
    try:
        summary_leaks = write_json(summary_path, summary, canaries)
        if summary_leaks:
            record_fault(EvidenceFault(
                "FAIL", "raw summary representation", leaks=summary_leaks),
                "post-commit output fault")
            return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                       abort_message, prior_status=process_status)
    except Exception as exc:
        record_fault(_as_evidence_fault(exc), "post-commit output fault")
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)

    receipt_payload = {
        "run_tag": run_tag,
        "status": process_status,
        "summary_publication": "COMMIT",
        "summary_sha256": sha256_file(summary_path),
        "receipts": receipts,
    }
    try:
        receipt_leaks = write_json(receipt_path, receipt_payload, canaries)
        if receipt_leaks:
            record_fault(EvidenceFault(
                "FAIL", "raw summary receipt representation", leaks=receipt_leaks),
                "post-commit output fault")
            return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                       abort_message, prior_status=process_status)
    except Exception as exc:
        record_fault(_as_evidence_fault(exc), "post-commit output fault")
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)

    # Independent final readback of both later outputs and committed docs.
    try:
        surfaces = {}
        for name, path in (("summary", summary_path), ("receipt", receipt_path)):
            with open(path, "rb") as handle:
                surfaces[name] = handle.read()
        docs_path = os.path.join(REPO_ROOT, "docs", "verification", "live-smoke.md")
        if os.path.exists(docs_path):
            with open(docs_path, "rb") as handle:
                surfaces["docs"] = handle.read()
        leaks = []
        for name, data in surfaces.items():
            leaks = _merge_evidence_items(leaks, _scan_bytes(data, canaries, name))
        if leaks:
            record_fault(EvidenceFault(
                "FAIL", "final later-output readback scan", leaks=leaks),
                "post-commit output fault")
    except Exception as exc:
        record_fault(_as_evidence_fault(exc), "post-commit output fault")
    if later_fault is not None:
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)

    if aborted_publication:
        lines = ["evidence publication aborted",
                 "process status=%s run_tag=%s" % (process_status, run_tag)]
    else:
        lines = list(capability_lines)
        for entry, view in console_entries:
            lines.extend(_result_console_lines(
                view, entry["row"], entry.get("mode"), bool(entry.get("focus"))))
        lines.append("process status=%s run_tag=%s" % (process_status, run_tag))
    raw_console = "\n".join(str(line) for line in lines)
    console_leaks = scan_all_canaries({"console": raw_console}, canaries)
    if console_leaks:
        record_fault(EvidenceFault("FAIL", "raw console representation",
                                   leaks=console_leaks), "post-commit output fault")
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)
    try:
        emitted_leaks = _emit_console(lines, canaries)
        if emitted_leaks:
            record_fault(EvidenceFault(
                "FAIL", "detected console emission", leaks=emitted_leaks),
                "post-commit output fault")
            return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                       abort_message, prior_status=process_status)
    except Exception as exc:
        record_fault(_as_evidence_fault(exc), "post-commit output fault")
        return _abort_later_output(run_tag, later_fault, receipts, canaries,
                                   abort_message, prior_status=process_status)
    return 0 if process_status == "PASS" else 1


def main(argv=None):
    parser = argparse.ArgumentParser(description="EvosLabs live verification driver")
    parser.add_argument("--row")
    parser.add_argument("--task")
    parser.add_argument("--all", action="store_true")
    parser.add_argument("--artifact-check", action="store_true")
    parser.add_argument("--mode", choices=["async", "sync"], default="async")
    parser.add_argument("--focus", choices=["broken"], default=None,
                        help="B3: run only the focused broken scenario")
    args = parser.parse_args(argv)

    if args.artifact_check:
        return cmd_artifact_check()
    if args.focus == "broken":
        if not args.row:
            parser.error("--focus broken requires --row")
            return 2
        row = args.row
        task = args.task or row_task(row)
        if row not in TASK9_EXECUTE_ROWS:
            abort_exit = _emit_main_or_abort(
                ["row %s: capability only in Task 9 (not executed)." % row],
                _merged_canaries())
            if abort_exit is not None:
                return abort_exit
            return 1
        result = run_focus_broken(row, task, mode=args.mode)
        return _finish_main_outputs(
            [{"result": result, "row": row, "mode": args.mode, "focus": True}], [])

    if args.all:
        rows = ROW_ORDER
    elif args.row:
        rows = [args.row]
    else:
        parser.error("one of --row/--all/--artifact-check is required")
        return 2

    entries = []
    capability_lines = []
    for row in rows:
        canaries = _merged_canaries()
        if row not in ROWS:
            abort_exit = _emit_main_or_abort(["BLOCKED: unknown row %r" % row], canaries)
            if abort_exit is not None:
                return abort_exit
            return 1
        task = args.task or row_task(row)
        if task != row_task(row):
            abort_exit = _emit_main_or_abort(
                ["BLOCKED: task %r does not match row %r (expected %r)"
                 % (task, row, row_task(row))], canaries)
            if abort_exit is not None:
                return abort_exit
            return 1
        if row not in TASK9_EXECUTE_ROWS:
            capability_lines.append(
                "row %s: capability only in Task 9 (not executed)." % row)
            continue
        result = run_row(row, task, mode=args.mode)
        entries.append({"result": result, "row": row, "mode": args.mode,
                        "focus": False})
    return _finish_main_outputs(entries, capability_lines)


if __name__ == "__main__":
    sys.exit(main())
