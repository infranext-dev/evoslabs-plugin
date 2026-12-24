#!/usr/bin/env python3
"""Artifact gate for the packaged EvosLabs plugin jar.

Exit 0 only when the descriptor, bytecode, and packaged classes satisfy the
approved artifact contract (docs/design/2026-12-24-public-and-1.21-support-design.md):

  - plugin.yml declares top-level api-version "1.21" and softdepend [Skript]
  - com/evoslabs/plugin/EvosLabsPlugin.class has class-file major version 65
    (Java 21), read from bytes 6-7 as big-endian
  - Gson is relocated to com/evoslabs/plugin/libs/gson/Gson.class
  - no bundled com/google/gson/, org/bukkit/, or ch/njol/skript/ entries
    (Paper and Skript are compileOnly and never shaded)
  - no entries under the approved finite test-harness prefix set

Output contract (review round 1 rulings):
  - One FAIL line per failed check, using fixed check identifiers and
    approved constants only. Actual descriptor values, descriptor lists,
    jar entry paths, entry counts, and file contents are never printed.
  - Descriptor parsing fails closed: only unindented top-level api-version
    and softdepend fields may pass; nested keys, literal-block content,
    duplicate target keys, malformed/mismatched quotes, and unsupported
    list styles are all rejected.
  - Every member-read failure becomes one sanitized FAIL line with a fixed
    member label and the exception type name only; no traceback, no
    exception message, no member contents.

Usage: python3 scripts/verify_artifact.py <plugin-jar>
Exit codes: 0 = contract satisfied, 1 = any check failed, 2 = usage error.
"""

import re
import sys
import zipfile

MAIN_CLASS = "com/evoslabs/plugin/EvosLabsPlugin.class"
RELOCATED_GSON_CLASS = "com/evoslabs/plugin/libs/gson/Gson.class"
EXPECTED_CLASS_MAJOR = 65  # Java 21 bytecode
EXPECTED_API_VERSION = "1.21"
REQUIRED_SOFTDEPEND = "Skript"
CLASS_MAGIC = b"\xca\xfe\xba\xbe"

FORBIDDEN_PREFIXES = (
    "com/google/gson/",  # Gson must be relocated, not bundled at its system path
    "org/bukkit/",  # Paper API is compileOnly, never shaded
    "ch/njol/skript/",  # Skript API is compileOnly, never shaded
)

# Approved finite set of well-known test-harness prefixes (controller ruling,
# review round 1). This defines the contract; it is not exhaustive
# test-class detection.
HARNESS_PREFIXES = (
    "junit/",
    "org/junit/",
    "org/opentest4j/",
    "org/apiguardian/",
    "org/mockito/",
    "org/mockbukkit/",
    "org/assertj/",
    "org/testng/",
    "org/hamcrest/",
)

TARGET_KEYS = ("api-version", "softdepend")

# A top-level key line: key at column 0, optional whitespace before the
# colon (YAML permits it and PyYAML treats "key : value" as the same
# top-level key, so spaced forms count as target-key occurrences and
# spaced duplicates fail closed), then end-of-line or whitespace before
# the value. "key:value" (no space after the colon) is not a block mapping
# and is ignored, failing closed.
_KEY_LINE = re.compile(r"^([A-Za-z0-9_.-]+)[ \t]*:(?:[ \t]+(.*))?$")


def _parse_scalar(raw):
    """Strictly parse one YAML scalar. Returns (status, value).

    Accepted: matched single/double quotes, or a plain scalar containing no
    quote characters. Mismatched, unterminated, or embedded quotes are
    "malformed" (fail closed).
    """
    raw = raw.strip()
    if not raw:
        return "malformed", None
    first = raw[0]
    if first in "\"'":
        if len(raw) < 2 or raw[-1] != first:
            return "malformed", None
        inner = raw[1:-1]
        if first in inner:
            return "malformed", None
        return "ok", inner
    if raw[-1] in "\"'":
        return "malformed", None
    if '"' in raw or "'" in raw:
        return "malformed", None
    return "ok", raw


def _parse_flow_list(raw):
    """Parse an inline flow list [a, b] of strict scalars.

    Any other list style (plain scalar, block style, unclosed bracket) is
    unsupported and returns "malformed" (fail closed toward rejection).
    """
    raw = raw.strip()
    if not (raw.startswith("[") and raw.endswith("]")):
        return "malformed", None
    inner = raw[1:-1].strip()
    if not inner:
        return "ok", []
    items = []
    for part in inner.split(","):
        status, value = _parse_scalar(part)
        if status != "ok":
            return "malformed", None
        items.append(value)
    return "ok", items


def parse_descriptor(text):
    """Parse top-level api-version and softdepend from plugin.yml text.

    Only unindented (column-0) key lines are considered; indented lines
    (nested keys, literal-block content) never satisfy a check. Duplicate
    target keys fail closed. Returns {key: (status, value)} where status
    is "ok", "missing", "duplicate", or "malformed".
    """
    occurrences = {key: [] for key in TARGET_KEYS}
    for line in text.splitlines():
        if not line.strip():
            continue
        if line[0] in " \t":
            continue  # nested key or block-scalar content: not top-level
        stripped = line.strip()
        if stripped.startswith("#") or stripped in ("---", "..."):
            continue
        match = _KEY_LINE.match(line)
        if not match:
            continue
        key, rest = match.group(1), match.group(2) or ""
        if key in occurrences:
            occurrences[key].append(rest)

    result = {}
    for key, rests in occurrences.items():
        if not rests:
            result[key] = ("missing", None)
        elif len(rests) > 1:
            result[key] = ("duplicate", None)
        elif key == "softdepend":
            result[key] = _parse_flow_list(rests[0])
        else:
            result[key] = _parse_scalar(rests[0])
    return result


def _read_member(jar, name, failures):
    """Read one jar member, or record one sanitized FAIL line and return None.

    Any read failure (BadZipFile, RuntimeError, NotImplementedError, ...)
    is reported with the fixed member label and exception type name only.
    """
    try:
        return jar.read(name)
    except Exception as exc:
        failures.append(
            "unreadable-member member=%s error=%s" % (name, type(exc).__name__)
        )
        return None


def verify_jar(path):
    """Return one sanitized line per failed check; an empty list means pass.

    Lines carry fixed check identifiers and approved constants only: never
    actual descriptor values, lists, entry paths, counts, or contents.
    """
    try:
        jar = zipfile.ZipFile(path)
    except Exception as exc:
        return ["unreadable-jar error=%s" % type(exc).__name__]
    with jar:
        try:
            names = jar.namelist()
        except Exception as exc:
            return ["unreadable-jar error=%s" % type(exc).__name__]
        failures = []

        # --- descriptor: plugin.yml ---
        if "plugin.yml" not in names:
            failures.append("missing-member member=plugin.yml")
        else:
            raw = _read_member(jar, "plugin.yml", failures)
            if raw is not None:
                fields = parse_descriptor(raw.decode("utf-8", "replace"))
                status, value = fields["api-version"]
                if status != "ok" or value != EXPECTED_API_VERSION:
                    failures.append('api-version expected="1.21"')
                status, items = fields["softdepend"]
                if status != "ok" or REQUIRED_SOFTDEPEND not in (items or []):
                    failures.append("softdepend expected=[Skript]")

        # --- bytecode: main class major version ---
        if MAIN_CLASS not in names:
            failures.append("missing-member member=%s" % MAIN_CLASS)
        else:
            data = _read_member(jar, MAIN_CLASS, failures)
            if data is not None:
                major = None
                if len(data) >= 8 and data[:4] == CLASS_MAGIC:
                    major = int.from_bytes(data[6:8], "big")
                if major != EXPECTED_CLASS_MAJOR:
                    failures.append("class-major expected=65")

        # --- relocated Gson ---
        if RELOCATED_GSON_CLASS not in names:
            failures.append("relocated-gson expected=%s" % RELOCATED_GSON_CLASS)

        # --- packaged entry names (fixed approved prefixes only) ---
        for prefix in FORBIDDEN_PREFIXES:
            if any(name.startswith(prefix) for name in names):
                failures.append("forbidden-entries prefix=%s" % prefix)
        for prefix in HARNESS_PREFIXES:
            if any(name.startswith(prefix) for name in names):
                failures.append("harness-entries prefix=%s" % prefix)

    return failures


def main(argv):
    if len(argv) != 2:
        print("usage: verify_artifact.py <plugin-jar>", file=sys.stderr)
        return 2
    failures = verify_jar(argv[1])
    for line in failures:
        print("FAIL: " + line)
    if failures:
        return 1
    print("OK: artifact contract satisfied")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
