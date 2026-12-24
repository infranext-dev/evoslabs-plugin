#!/usr/bin/env python3
"""Artifact gate for the packaged EvosLabs plugin jar.

Exit 0 only when the descriptor, bytecode, and packaged classes satisfy the
approved artifact contract (docs/design/2026-12-24-public-and-1.21-support-design.md):

  - plugin.yml declares api-version "1.21" and softdepend includes Skript
  - com/evoslabs/plugin/EvosLabsPlugin.class has class-file major version 65
    (Java 21), read from bytes 6-7 as big-endian
  - Gson is relocated to com/evoslabs/plugin/libs/gson/Gson.class
  - no bundled com/google/gson/, org/bukkit/, or ch/njol/skript/ entries
    (Paper and Skript are compileOnly and never shaded)
  - no test-harness classes packaged

Prints one line per failed check. Never prints file contents or credentials.

Usage: python3 scripts/verify_artifact.py <plugin-jar>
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

TEST_HARNESS_PREFIXES = (
    "org/junit/",
    "org/opentest4j/",
    "org/apiguardian/",
    "org/mockito/",
    "org/mockbukkit/",
    "org/assertj/",
)


def descriptor_fields(text):
    """Extract the api-version scalar and softdepend list from plugin.yml text."""
    api_version = None
    softdepend = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        match = re.match(r"^api-version:\s*[\"']?([^\"'\s]+)[\"']?\s*$", stripped)
        if match:
            api_version = match.group(1)
        match = re.match(r"^softdepend:\s*\[(.*)\]\s*$", stripped)
        if match:
            softdepend = [
                part.strip().strip("\"'")
                for part in match.group(1).split(",")
                if part.strip()
            ]
    return api_version, softdepend


def verify_jar(path):
    """Return one line per failed check; an empty list means the jar passes."""
    try:
        jar = zipfile.ZipFile(path)
    except (OSError, zipfile.BadZipFile) as exc:
        return ["cannot open jar (%s)" % type(exc).__name__]
    with jar:
        names = jar.namelist()
        failures = []

        if "plugin.yml" not in names:
            failures.append("missing plugin.yml descriptor")
        else:
            text = jar.read("plugin.yml").decode("utf-8", "replace")
            api_version, softdepend = descriptor_fields(text)
            if api_version != EXPECTED_API_VERSION:
                failures.append(
                    "plugin.yml api-version %r (expected %r)"
                    % (api_version, EXPECTED_API_VERSION)
                )
            if REQUIRED_SOFTDEPEND not in softdepend:
                failures.append(
                    "plugin.yml softdepend %r (expected to include %r)"
                    % (softdepend, REQUIRED_SOFTDEPEND)
                )

        if MAIN_CLASS not in names:
            failures.append("missing main class " + MAIN_CLASS)
        else:
            data = jar.read(MAIN_CLASS)
            if len(data) < 8 or data[:4] != CLASS_MAGIC:
                failures.append(MAIN_CLASS + " is not a valid class file")
            else:
                major = int.from_bytes(data[6:8], "big")
                if major != EXPECTED_CLASS_MAJOR:
                    failures.append(
                        "class major %d in %s (expected %d)"
                        % (major, MAIN_CLASS, EXPECTED_CLASS_MAJOR)
                    )

        if RELOCATED_GSON_CLASS not in names:
            failures.append("missing relocated Gson class " + RELOCATED_GSON_CLASS)

        for prefix in FORBIDDEN_PREFIXES + TEST_HARNESS_PREFIXES:
            count = sum(1 for name in names if name.startswith(prefix))
            if count:
                failures.append(
                    "forbidden packaged entries under %s (%d found)" % (prefix, count)
                )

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
