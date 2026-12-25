"""Fixture tests for the plugin artifact gate (scripts/verify_artifact.py).

Each fixture is a temporary jar built with zipfile. The gate is exercised
through its real command-line interface with an explicit subprocess timeout:

  - acceptance: exit 0, empty stderr, OK line on stdout;
  - rejection: exit 1, empty stderr, expected sanitized FAIL line on stdout.

Sanitization contract under test: gate output uses fixed check identifiers
and approved constants only. Actual descriptor values, descriptor lists,
jar entry paths, and file contents must never appear on stdout or stderr
(sentinel-secret fixtures prove this).

Run from the repository root:
    python3 -m unittest scripts/test_verify_artifact.py -v
"""

import os
import subprocess
import sys
import tempfile
import unittest
import zipfile

SCRIPTS_DIR = os.path.dirname(os.path.abspath(__file__))
VERIFY_SCRIPT = os.path.join(SCRIPTS_DIR, "verify_artifact.py")
TIMEOUT_SECONDS = 30

MAIN_CLASS = "com/evoslabs/plugin/EvosLabsPlugin.class"
RELOCATED_GSON_CLASS = "com/evoslabs/plugin/libs/gson/Gson.class"

# Approved finite test-harness prefix set (controller ruling, review round 1).
# This defines the contract; it is not exhaustive test-class detection.
APPROVED_HARNESS_PREFIXES = (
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

# Synthetic secret used to prove gate output discloses no descriptor data.
SENTINEL = "SENTINEL-SECRET-7f3a9c2e1b"

VALID_PLUGIN_YML = (
    "name: EvosLabs\n"
    'version: "0.1.0"\n'
    "main: com.evoslabs.plugin.EvosLabsPlugin\n"
    'api-version: "1.21"\n'
    "softdepend: [Skript]\n"
)


def class_bytes(major):
    """Minimal class-file header: magic, minor 0, then the big-endian major."""
    return (
        b"\xca\xfe\xba\xbe"
        + (0).to_bytes(2, "big")
        + major.to_bytes(2, "big")
        + b"\x00" * 16
    )


def write_jar(path, plugin_yml=VALID_PLUGIN_YML, major=65, extra=None, skip=()):
    """Write a fixture jar (stored entries). `extra` adds, `skip` removes."""
    entries = {
        "plugin.yml": plugin_yml.encode("utf-8"),
        MAIN_CLASS: class_bytes(major),
        RELOCATED_GSON_CLASS: class_bytes(major),
        "com/evoslabs/plugin/api/EvosApi.class": class_bytes(major),
    }
    if extra:
        entries.update(extra)
    for name in skip:
        entries.pop(name, None)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as jar:
        for name, data in entries.items():
            jar.writestr(name, data)


def _member_header_offsets(jar_path, member):
    """Return (local_header_offset, central_header_offset, data_offset)."""
    with zipfile.ZipFile(jar_path) as jar:
        local_off = jar.getinfo(member).header_offset
    with open(jar_path, "rb") as handle:
        handle.seek(local_off)
        local = handle.read(30)
        if local[:4] != b"PK\x03\x04":
            raise AssertionError("bad local header for " + member)
        name_len = int.from_bytes(local[26:28], "little")
        extra_len = int.from_bytes(local[28:30], "little")
        data_off = local_off + 30 + name_len + extra_len
        handle.seek(0)
        blob = handle.read()
    central_off = None
    idx = blob.find(b"PK\x01\x02")
    while idx != -1:
        name_len = int.from_bytes(blob[idx + 28:idx + 30], "little")
        name = blob[idx + 46:idx + 46 + name_len].decode("utf-8")
        if name == member:
            central_off = idx
            break
        idx = blob.find(b"PK\x01\x02", idx + 1)
    if central_off is None:
        raise AssertionError("member missing from central directory: " + member)
    return local_off, central_off, data_off


def corrupt_member_data(jar_path, member):
    """Flip one stored data byte so member reads fail CRC (BadZipFile)."""
    _, _, data_off = _member_header_offsets(jar_path, member)
    with open(jar_path, "r+b") as handle:
        handle.seek(data_off)
        original = handle.read(1)
        handle.seek(data_off)
        handle.write(bytes([original[0] ^ 0xFF]))


def patch_member_compression_method(jar_path, member, method):
    """Set an unsupported compression method in both headers (NotImplementedError)."""
    local_off, central_off, _ = _member_header_offsets(jar_path, member)
    with open(jar_path, "r+b") as handle:
        for base, delta in ((local_off, 8), (central_off, 10)):
            handle.seek(base + delta)
            handle.write(method.to_bytes(2, "little"))


def set_member_encrypted(jar_path, member):
    """Set general-purpose bit 0 in both headers so reads raise RuntimeError."""
    local_off, central_off, _ = _member_header_offsets(jar_path, member)
    with open(jar_path, "r+b") as handle:
        for base, delta in ((local_off, 6), (central_off, 8)):
            handle.seek(base + delta)
            flags = int.from_bytes(handle.read(2), "little")
            handle.seek(base + delta)
            handle.write((flags | 1).to_bytes(2, "little"))


class VerifyArtifactFixtureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def jar_path(self, name):
        return os.path.join(self.tmp.name, name)

    def run_gate(self, *argv):
        return subprocess.run(
            [sys.executable, VERIFY_SCRIPT] + list(argv),
            capture_output=True,
            text=True,
            timeout=TIMEOUT_SECONDS,
        )

    def assert_accepted(self, result):
        self.assertEqual(
            result.returncode,
            0,
            msg="stdout=%r stderr=%r" % (result.stdout, result.stderr),
        )
        self.assertEqual(result.stderr, "", msg="stderr must be empty")
        self.assertIn("OK", result.stdout)
        self.assertNotIn("FAIL", result.stdout)

    def assert_rejected(self, result, *expected_fragments):
        self.assertEqual(
            result.returncode,
            1,
            msg="stdout=%r stderr=%r" % (result.stdout, result.stderr),
        )
        self.assertEqual(
            result.stderr,
            "",
            msg="stderr must be empty (no traceback), got %r" % result.stderr,
        )
        self.assertNotIn("Traceback", result.stdout)
        for fragment in expected_fragments:
            self.assertIn(fragment, result.stdout)

    # --- acceptance fixture -------------------------------------------------

    def test_valid_java_21_jar_is_accepted(self):
        jar = self.jar_path("valid-java-21.jar")
        write_jar(jar)
        self.assert_accepted(self.run_gate(jar))

    # --- brief rejection fixtures -------------------------------------------

    def test_major_69_jar_is_rejected(self):
        jar = self.jar_path("major-69.jar")
        write_jar(jar, major=69)
        result = self.run_gate(jar)
        self.assert_rejected(result, "class-major expected=65")
        # The actual major read from the artifact must never be printed.
        self.assertNotIn("69", result.stdout)
        self.assertNotIn("69", result.stderr)

    def test_api_26_jar_is_rejected(self):
        jar = self.jar_path("api-26.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                'api-version: "1.21"', 'api-version: "26.3"'
            ),
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, 'api-version expected="1.21"')
        # The actual descriptor value must never be printed.
        self.assertNotIn("26.3", result.stdout)
        self.assertNotIn("26.3", result.stderr)

    def test_system_gson_jar_is_rejected(self):
        jar = self.jar_path("system-gson.jar")
        write_jar(jar, extra={"com/google/gson/Gson.class": class_bytes(65)})
        self.assert_rejected(
            self.run_gate(jar), "forbidden-entries prefix=com/google/gson/"
        )

    def test_bundled_api_jar_is_rejected(self):
        jar = self.jar_path("bundled-api.jar")
        write_jar(
            jar,
            extra={
                "org/bukkit/Bukkit.class": class_bytes(65),
                "ch/njol/skript/Skript.class": class_bytes(65),
            },
        )
        self.assert_rejected(
            self.run_gate(jar),
            "forbidden-entries prefix=org/bukkit/",
            "forbidden-entries prefix=ch/njol/skript/",
        )

    # --- further contract rejections ----------------------------------------

    def test_missing_relocated_gson_is_rejected(self):
        jar = self.jar_path("missing-relocated-gson.jar")
        write_jar(jar, skip={RELOCATED_GSON_CLASS})
        self.assert_rejected(
            self.run_gate(jar),
            "relocated-gson expected=" + RELOCATED_GSON_CLASS,
        )

    def test_missing_softdepend_skript_is_rejected(self):
        jar = self.jar_path("missing-softdepend.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace("softdepend: [Skript]\n", ""),
        )
        self.assert_rejected(self.run_gate(jar), "softdepend expected=[Skript]")

    def test_missing_main_class_is_rejected(self):
        jar = self.jar_path("missing-main-class.jar")
        write_jar(jar, skip={MAIN_CLASS})
        self.assert_rejected(
            self.run_gate(jar), "missing-member member=" + MAIN_CLASS
        )

    def test_missing_plugin_yml_is_rejected(self):
        jar = self.jar_path("missing-plugin-yml.jar")
        write_jar(jar, skip={"plugin.yml"})
        self.assert_rejected(
            self.run_gate(jar), "missing-member member=plugin.yml"
        )

    # --- approved finite test-harness prefix set -----------------------------

    def test_test_harness_classes_are_rejected(self):
        jar = self.jar_path("test-harness.jar")
        write_jar(
            jar, extra={"org/junit/jupiter/api/Test.class": class_bytes(65)}
        )
        self.assert_rejected(
            self.run_gate(jar), "harness-entries prefix=org/junit/"
        )

    def test_junit_prefix_is_rejected(self):
        jar = self.jar_path("harness-junit.jar")
        write_jar(jar, extra={"junit/framework/TestCase.class": class_bytes(65)})
        self.assert_rejected(self.run_gate(jar), "harness-entries prefix=junit/")

    def test_testng_prefix_is_rejected(self):
        jar = self.jar_path("harness-testng.jar")
        write_jar(jar, extra={"org/testng/AfterClass.class": class_bytes(65)})
        self.assert_rejected(
            self.run_gate(jar), "harness-entries prefix=org/testng/"
        )

    def test_hamcrest_prefix_is_rejected(self):
        jar = self.jar_path("harness-hamcrest.jar")
        write_jar(jar, extra={"org/hamcrest/Matcher.class": class_bytes(65)})
        self.assert_rejected(
            self.run_gate(jar), "harness-entries prefix=org/hamcrest/"
        )

    def test_all_approved_harness_prefixes_are_rejected(self):
        for prefix in APPROVED_HARNESS_PREFIXES:
            with self.subTest(prefix=prefix):
                jar = self.jar_path("harness-all-" + prefix.replace("/", "_"))
                write_jar(jar, extra={prefix + "Probe.class": class_bytes(65)})
                self.assert_rejected(
                    self.run_gate(jar), "harness-entries prefix=" + prefix
                )

    # --- strict top-level descriptor parsing (fail closed) ------------------

    def test_nested_keys_are_rejected(self):
        jar = self.jar_path("nested-keys.jar")
        write_jar(
            jar,
            plugin_yml=(
                "name: EvosLabs\n"
                'version: "0.1.0"\n'
                "main: com.evoslabs.plugin.EvosLabsPlugin\n"
                "settings:\n"
                '  api-version: "1.21"\n'
                "  softdepend: [Skript]\n"
            ),
        )
        self.assert_rejected(
            self.run_gate(jar),
            'api-version expected="1.21"',
            "softdepend expected=[Skript]",
        )

    def test_literal_block_keys_are_rejected(self):
        jar = self.jar_path("literal-block.jar")
        write_jar(
            jar,
            plugin_yml=(
                "name: EvosLabs\n"
                'version: "0.1.0"\n'
                "main: com.evoslabs.plugin.EvosLabsPlugin\n"
                "description: |\n"
                '  api-version: "1.21"\n'
                "  softdepend: [Skript]\n"
            ),
        )
        self.assert_rejected(
            self.run_gate(jar),
            'api-version expected="1.21"',
            "softdepend expected=[Skript]",
        )

    def test_mismatched_quote_api_version_is_rejected(self):
        jar = self.jar_path("mismatched-quote.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                'api-version: "1.21"', "api-version: \"1.21'"
            ),
        )
        self.assert_rejected(self.run_gate(jar), 'api-version expected="1.21"')

    def test_unterminated_quote_api_version_is_rejected(self):
        jar = self.jar_path("unterminated-quote.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                'api-version: "1.21"', 'api-version: "1.21'
            ),
        )
        self.assert_rejected(self.run_gate(jar), 'api-version expected="1.21"')

    def test_duplicate_api_version_key_is_rejected(self):
        jar = self.jar_path("duplicate-api-version.jar")
        # Same valid value twice: duplicates must still fail closed.
        write_jar(jar, plugin_yml=VALID_PLUGIN_YML + 'api-version: "1.21"\n')
        self.assert_rejected(self.run_gate(jar), 'api-version expected="1.21"')

    def test_duplicate_softdepend_key_is_rejected(self):
        jar = self.jar_path("duplicate-softdepend.jar")
        write_jar(jar, plugin_yml=VALID_PLUGIN_YML + "softdepend: [Skript]\n")
        self.assert_rejected(self.run_gate(jar), "softdepend expected=[Skript]")

    def test_spaced_duplicate_api_version_key_is_rejected(self):
        # YAML permits whitespace before the mapping colon, so the spaced
        # line is the same top-level key (PyYAML safe_load agrees and lets
        # it override the value). The duplicate must fail closed, and the
        # spaced duplicate's actual value must not leak into the output.
        jar = self.jar_path("spaced-duplicate-api-version.jar")
        write_jar(jar, plugin_yml=VALID_PLUGIN_YML + 'api-version : "26.3"\n')
        result = self.run_gate(jar)
        self.assert_rejected(result, 'api-version expected="1.21"')
        self.assertNotIn("26.3", result.stdout)
        self.assertNotIn("26.3", result.stderr)

    def test_spaced_duplicate_softdepend_key_is_rejected(self):
        # Same top-level key spelled with a space before the colon; the
        # duplicate must fail closed and its list content must not leak.
        jar = self.jar_path("spaced-duplicate-softdepend.jar")
        write_jar(jar, plugin_yml=VALID_PLUGIN_YML + "softdepend : [Other]\n")
        result = self.run_gate(jar)
        self.assert_rejected(result, "softdepend expected=[Skript]")
        self.assertNotIn("Other", result.stdout)
        self.assertNotIn("Other", result.stderr)

    def test_malformed_softdepend_list_is_rejected(self):
        jar = self.jar_path("malformed-softdepend.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                "softdepend: [Skript]", "softdepend: [Skript"
            ),
        )
        self.assert_rejected(self.run_gate(jar), "softdepend expected=[Skript]")

    def test_plain_scalar_softdepend_is_rejected(self):
        jar = self.jar_path("plain-softdepend.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                "softdepend: [Skript]", "softdepend: Skript"
            ),
        )
        self.assert_rejected(self.run_gate(jar), "softdepend expected=[Skript]")

    def test_block_style_softdepend_is_rejected(self):
        # Block-style lists remain unsupported: this fails safe toward rejection.
        jar = self.jar_path("block-softdepend.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                "softdepend: [Skript]", "softdepend:\n  - Skript"
            ),
        )
        self.assert_rejected(self.run_gate(jar), "softdepend expected=[Skript]")

    # --- member-read failures become one sanitized line ---------------------

    def test_corrupt_plugin_yml_member_is_rejected(self):
        jar = self.jar_path("corrupt-plugin-yml.jar")
        write_jar(jar)
        corrupt_member_data(jar, "plugin.yml")
        self.assert_rejected(
            self.run_gate(jar),
            "unreadable-member member=plugin.yml error=BadZipFile",
        )

    def test_corrupt_main_class_member_is_rejected(self):
        jar = self.jar_path("corrupt-main-class.jar")
        write_jar(jar)
        corrupt_member_data(jar, MAIN_CLASS)
        self.assert_rejected(
            self.run_gate(jar),
            "unreadable-member member=%s error=BadZipFile" % MAIN_CLASS,
        )

    def test_unsupported_compression_member_is_rejected(self):
        jar = self.jar_path("unsupported-compression.jar")
        write_jar(jar)
        patch_member_compression_method(jar, "plugin.yml", 95)
        self.assert_rejected(
            self.run_gate(jar),
            "unreadable-member member=plugin.yml error=NotImplementedError",
        )

    def test_encrypted_member_is_rejected(self):
        jar = self.jar_path("encrypted-member.jar")
        write_jar(jar)
        set_member_encrypted(jar, MAIN_CLASS)
        self.assert_rejected(
            self.run_gate(jar),
            "unreadable-member member=%s error=RuntimeError" % MAIN_CLASS,
        )

    # --- sentinel-secret sanitization ----------------------------------------

    def test_descriptor_secret_does_not_leak(self):
        jar = self.jar_path("sentinel-descriptor.jar")
        write_jar(
            jar,
            plugin_yml=(
                "name: EvosLabs\n"
                'version: "0.1.0"\n'
                "main: com.evoslabs.plugin.EvosLabsPlugin\n"
                'description: "top ' + SENTINEL + ' secret"\n'
                'api-version: "' + SENTINEL + '"\n'
                "softdepend: [Skript, '" + SENTINEL + "']\n"
            ),
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, 'api-version expected="1.21"')
        self.assertNotIn(SENTINEL, result.stdout)
        self.assertNotIn(SENTINEL, result.stderr)

    def test_entry_path_secret_does_not_leak(self):
        jar = self.jar_path("sentinel-path.jar")
        write_jar(
            jar, extra={"com/google/gson/" + SENTINEL + ".class": class_bytes(65)}
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, "forbidden-entries prefix=com/google/gson/")
        self.assertNotIn(SENTINEL, result.stdout)
        self.assertNotIn(SENTINEL, result.stderr)

    def test_accepted_output_discloses_no_descriptor_data(self):
        jar = self.jar_path("sentinel-accepted.jar")
        write_jar(jar, plugin_yml=VALID_PLUGIN_YML + 'description: "' + SENTINEL + '"\n')
        result = self.run_gate(jar)
        self.assert_accepted(result)
        self.assertNotIn(SENTINEL, result.stdout)
        self.assertNotIn(SENTINEL, result.stderr)

    # --- CLI behavior ---------------------------------------------------------

    def test_missing_jar_file_is_rejected(self):
        result = self.run_gate(self.jar_path("does-not-exist.jar"))
        self.assert_rejected(result, "unreadable-jar error=FileNotFoundError")

    def test_usage_error_exits_2(self):
        result = self.run_gate()
        self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main()
