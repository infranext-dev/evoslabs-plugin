"""Plugin-local loopback mock of the EvosLabs backend (Task 9, ruling B1).

Python standard library only. Binds 127.0.0.1 on an ephemeral port (port 0) and
implements the seven routes used by the plugin's EvosApi, with the exact
ApiTypes.java field names:

    POST /v1/servers/link                 {code, previousToken, info} -> LinkResponse
    POST /v1/servers/poll                 {info}                       -> PollResponse
    GET  /v1/servers/snapshot                                        -> Snapshot
    POST /v1/servers/files                 {snapshotId, paths}         -> FilesResponse
    POST /v1/servers/jobs/<id>/result      <SyncResult>                -> {}
    POST /v1/servers/request-sync          {}                          -> {}
    POST /v1/servers/unlink                {}                          -> {}

Security contract (rulings A2/A3/A10):
  - Pairing codes are random, single-use, and minted via mint_pairing_code().
  - The mock stores ONLY SHA-256 hashes of pairing codes and bearer tokens. Raw
    codes/tokens are returned to the caller once and never written to any event,
    result, or evidence structure. driver evidence exposes hashes only.
  - A stale files snapshot is rejected with HTTP 409 and ErrorBody.code
    "stale_snapshot"; the mock never retries on the plugin's behalf.
  - Re-linking with a previousToken revokes that previous token; unlink revokes
    the presented token. Revoked/unknown tokens get HTTP 401.

This module never logs request bodies, headers, codes, or tokens. The HTTP
handler silences the default request logging.
"""

import hashlib
import json
import re
import secrets
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def _sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _now_ms():
    return int(time.time() * 1000)


class LiveMockBackend:
    """In-process loopback mock plus the driver surface used by live_verify.py."""

    def __init__(self):
        self._lock = threading.RLock()
        self._server = None
        self._thread = None
        self.port = 0
        self.base_url = ""

        # Pairing codes: sha256(code) -> {"used": bool}. Raw codes are never stored.
        self._pairing = {}
        # Valid bearer tokens: sha256(token) -> {"serverId": str}. Raw tokens never stored.
        self._tokens = {}
        # Revoked token hashes (sha256 hex strings).
        self._revoked = set()
        # Issued token hashes, in order (evidence; hashes only).
        self._token_hashes = []

        # Project / file state.
        self._project_id = "project-local"
        self._project_name = "Local Project"
        self._manifest = {
            "fork": "Paper",
            "mcVersion": "1.21",
            "skriptVersion": "2.9.0",
            "addons": [],
            "sharedVars": [],
        }
        # path -> {"content", "sha256", "size", "revision"}
        self._files = {}
        self._files_version = 0
        self._snapshot_counter = 0
        self._latest_snapshot_id = None

        # Job queue (one-job claiming: poll pops one at a time).
        self._pending_jobs = []

        # Recorded evidence (hashes / non-secret fields only).
        self._poll_events = []
        self._claim_events = []   # B4: job-specific claim/delivery events (job id)
        self._request_events = []
        self._results = []
        self._link_events = []
        self._server_counter = 0

    # ── lifecycle ────────────────────────────────────────────────────

    def start(self):
        """Bind 127.0.0.1 on an ephemeral port and serve in a daemon thread."""
        outer = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):  # never log requests (may carry secrets)
                pass

            def _read_json(self):
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0:
                    return {}
                raw = self.rfile.read(length)
                if not raw.strip():
                    return {}
                return json.loads(raw.decode("utf-8"))

            def _send(self, obj, status=200):
                body = json.dumps(obj).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def _bearer_hash(self):
                header = self.headers.get("Authorization") or ""
                if not header.startswith("Bearer "):
                    return None
                return _sha256(header[len("Bearer "):].strip())

            def _require_auth(self):
                """Return the authenticated token hash, or send 401 and return None."""
                token_hash = self._bearer_hash()
                with outer._lock:
                    valid = (token_hash is not None
                             and token_hash in outer._tokens
                             and token_hash not in outer._revoked)
                if not valid:
                    self._send({"error": "Unauthorized", "code": "unauthorized"}, 401)
                    return None
                return token_hash

            def do_GET(self):
                if self.path == "/v1/servers/snapshot":
                    token_hash = self._require_auth()
                    if token_hash is None:
                        return
                    outer._handle_snapshot(self, token_hash)
                else:
                    self._send({"error": "Not found", "code": "not_found"}, 404)

            def do_POST(self):
                path = self.path
                if path == "/v1/servers/link":
                    outer._handle_link(self)
                elif path == "/v1/servers/poll":
                    token_hash = self._require_auth()
                    if token_hash is None:
                        return
                    outer._handle_poll(self, token_hash)
                elif path == "/v1/servers/files":
                    token_hash = self._require_auth()
                    if token_hash is None:
                        return
                    outer._handle_files(self, token_hash)
                elif path == "/v1/servers/request-sync":
                    token_hash = self._require_auth()
                    if token_hash is None:
                        return
                    outer._handle_request_sync(self, token_hash)
                elif path == "/v1/servers/unlink":
                    token_hash = self._require_auth()
                    if token_hash is None:
                        return
                    outer._handle_unlink(self, token_hash)
                else:
                    match = re.match(r"^/v1/servers/jobs/([^/]+)/result$", path)
                    if match:
                        token_hash = self._require_auth()
                        if token_hash is None:
                            return
                        outer._handle_result(self, token_hash, match.group(1))
                    else:
                        self._send({"error": "Not found", "code": "not_found"}, 404)

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._server.server_address[1]
        self.base_url = "http://127.0.0.1:%d" % self.port
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()

    def stop(self):
        """Stop serving and release the port. Idempotent."""
        server = self._server
        self._server = None
        if server is not None:
            try:
                server.shutdown()
            finally:
                server.server_close()
        thread = self._thread
        self._thread = None
        if thread is not None:
            thread.join(timeout=5)

    # ── route handlers (called on server threads) ────────────────────

    def _handle_link(self, handler):
        try:
            body = handler._read_json()
        except (ValueError, UnicodeDecodeError):
            handler._send({"error": "Malformed JSON", "code": "bad_json"}, 400)
            return
        info = body.get("info")
        error = self._validate_fingerprint(info)
        if error is not None:
            handler._send({"error": error, "code": "invalid_fingerprint"}, 400)
            return

        code = body.get("code") or ""
        code_hash = _sha256(code)
        with self._lock:
            record = self._pairing.get(code_hash)
            if record is None:
                handler._send({"error": "Unknown pairing code",
                               "code": "unknown_pairing_code"}, 404)
                return
            if record["used"]:
                handler._send({"error": "Pairing code already used",
                               "code": "pairing_code_reused"}, 409)
                return
            record["used"] = True

            # Previous-token revocation on re-link.
            previous = body.get("previousToken")
            if previous:
                prev_hash = _sha256(previous)
                if prev_hash in self._tokens:
                    self._tokens.pop(prev_hash, None)
                    self._revoked.add(prev_hash)

            token = secrets.token_urlsafe(32)
            token_hash = _sha256(token)
            self._server_counter += 1
            server_id = "server-%d" % self._server_counter
            self._tokens[token_hash] = {"serverId": server_id}
            self._token_hashes.append(token_hash)
            self._link_events.append({"at": _now_ms(), "tokenSha256": token_hash,
                                      "serverId": server_id})
            response = {
                "serverId": server_id,
                "token": token,
                "project": {
                    "id": self._project_id,
                    "name": self._project_name,
                    "manifest": dict(self._manifest),
                },
                "warnings": [],
            }
        handler._send(response, 200)

    @staticmethod
    def _validate_fingerprint(info):
        if not isinstance(info, dict):
            return "Missing server fingerprint"
        for field in ("fork", "mcVersion", "pluginVersion"):
            value = info.get(field)
            if value is None or (isinstance(value, str) and not value.strip()):
                return "Invalid server fingerprint: %s" % field
        addons = info.get("addons")
        if addons is not None and not isinstance(addons, list):
            return "Invalid server fingerprint: addons"
        return None

    def _handle_poll(self, handler, token_hash):
        try:
            body = handler._read_json()
        except (ValueError, UnicodeDecodeError):
            body = {}
        with self._lock:
            job = self._pending_jobs.pop(0) if self._pending_jobs else None
            delivered_id = job.get("id") if job else None
            self._poll_events.append({"at": _now_ms(), "tokenSha256": token_hash,
                                      "info": body.get("info"),
                                      "jobId": delivered_id})
            if job is not None:
                # B4: job-specific claim/delivery event. Routine heartbeat polls
                # (no job delivered) never appear here and cannot satisfy a claim
                # wait; the claim poll is excluded from pending-heartbeat counts.
                self._claim_events.append({"at": _now_ms(), "jobId": delivered_id,
                                           "tokenSha256": token_hash})
            response = {
                "projectId": self._project_id,
                "manifest": dict(self._manifest),
                "job": job,
            }
        handler._send(response, 200)

    def _handle_snapshot(self, handler, token_hash):
        with self._lock:
            self._snapshot_counter += 1
            snapshot_id = "snap-%d" % self._snapshot_counter
            self._latest_snapshot_id = snapshot_id
            files = [{
                "path": path,
                "sha256": entry["sha256"],
                "size": entry["size"],
                "revision": entry["revision"],
            } for path, entry in sorted(self._files.items())]
            response = {
                "snapshotId": snapshot_id,
                "manifest": dict(self._manifest),
                "files": files,
            }
        handler._send(response, 200)

    def _handle_files(self, handler, token_hash):
        try:
            body = handler._read_json()
        except (ValueError, UnicodeDecodeError):
            body = {}
        snapshot_id = body.get("snapshotId")
        paths = body.get("paths") or []
        with self._lock:
            if snapshot_id != self._latest_snapshot_id:
                handler._send({"error": "Stale snapshot; re-fetch the snapshot",
                               "code": "stale_snapshot"}, 409)
                return
            files = []
            for path in paths:
                entry = self._files.get(path)
                if entry is None:
                    continue
                files.append({
                    "path": path,
                    "sha256": entry["sha256"],
                    "content": entry["content"],
                    "revision": entry["revision"],
                })
        handler._send({"files": files}, 200)

    def _handle_result(self, handler, token_hash, job_id):
        try:
            body = handler._read_json()
        except (ValueError, UnicodeDecodeError):
            body = {}
        with self._lock:
            self._results.append({"jobId": job_id, "result": body,
                                  "tokenSha256": token_hash, "at": _now_ms()})
        handler._send({}, 200)

    def _handle_request_sync(self, handler, token_hash):
        with self._lock:
            self._request_events.append({"at": _now_ms(), "tokenSha256": token_hash})
        handler._send({}, 200)

    def _handle_unlink(self, handler, token_hash):
        with self._lock:
            self._tokens.pop(token_hash, None)
            self._revoked.add(token_hash)
        handler._send({}, 200)

    # ── driver surface (used by tests and live_verify.py) ────────────

    def mint_pairing_code(self):
        """Return a new random single-use pairing code (raw, shown once to the driver)."""
        code = secrets.token_hex(4)
        with self._lock:
            self._pairing[_sha256(code)] = {"used": False}
        return code

    def set_files(self, files):
        """Set the remote project files: {path: content}. Invalidates prior snapshots."""
        with self._lock:
            new_files = {}
            for path, content in files.items():
                previous = self._files.get(path)
                revision = 1 if previous is None else (
                    previous["revision"] + 1
                    if previous["content"] != content else previous["revision"])
                new_files[path] = {
                    "content": content,
                    "sha256": _sha256(content),
                    "size": len(content.encode("utf-8")),
                    "revision": revision,
                }
            self._files = new_files
            self._files_version += 1
            # Any change invalidates the previously issued snapshot id.
            self._latest_snapshot_id = None

    def set_manifest(self, manifest):
        """Override the project manifest returned by poll/snapshot/link."""
        with self._lock:
            self._manifest = dict(manifest)

    def queue_job_on_request_sync(self, job_id, full_reload=False):
        """Queue a backend job for delivery on the next poll (one at a time).

        In the live flow the driver calls this to simulate the backend queuing
        work — including in response to /evos sync (the request-sync route records
        the request event; the driver queues the job it wants delivered next).
        """
        with self._lock:
            self._pending_jobs.append({
                "id": job_id,
                "requestedAt": _now_ms(),
                "fullReload": bool(full_reload),
            })

    def results(self):
        """Recorded job results: [{"jobId", "result", "tokenSha256", "at"}]."""
        with self._lock:
            return list(self._results)

    def poll_events(self):
        """Recorded poll events (token represented only by its SHA-256).

        B4: each event carries ``jobId`` — the delivered job id, or None for a
        routine heartbeat poll that delivered no job.
        """
        with self._lock:
            return list(self._poll_events)

    def claim_events(self):
        """B4: job-specific claim/delivery events: [{"at", "jobId", "tokenSha256"}].

        Only polls that actually delivered a queued job appear here; routine
        heartbeat polls never do, so they cannot satisfy a claim wait.
        """
        with self._lock:
            return list(self._claim_events)

    def request_events(self):
        """Recorded request-sync events (token represented only by its SHA-256)."""
        with self._lock:
            return list(self._request_events)

    def link_events(self):
        """Recorded link events (token represented only by its SHA-256)."""
        with self._lock:
            return list(self._link_events)

    def revoked(self):
        """SHA-256 hashes of revoked tokens (never raw tokens)."""
        with self._lock:
            return sorted(self._revoked)

    def token_hashes(self):
        """SHA-256 hashes of issued tokens, in order (never raw tokens)."""
        with self._lock:
            return list(self._token_hashes)


def main():
    """Standalone runner: serve until interrupted. Prints only the loopback URL."""
    mock = LiveMockBackend()
    mock.start()
    print("mock listening on %s" % mock.base_url)
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass
    finally:
        mock.stop()


if __name__ == "__main__":
    main()
