"""Fixture tests for the plugin artifact gate (scripts/verify_artifact.py).

Each fixture is a temporary jar built with zipfile. The gate is exercised
through its real command-line interface: exit 0 only when the jar satisfies
the approved artifact contract, one printed line per failed check otherwise.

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

MAIN_CLASS = "com/evoslabs/plugin/EvosLabsPlugin.class"
RELOCATED_GSON_CLASS = "com/evoslabs/plugin/libs/gson/Gson.class"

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
    """Write a fixture jar. `extra` adds entries, `skip` removes default ones."""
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
    with zipfile.ZipFile(path, "w") as jar:
        for name, data in entries.items():
            jar.writestr(name, data)


class VerifyArtifactFixtureTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def jar_path(self, name):
        return os.path.join(self.tmp.name, name)

    def run_gate(self, jar):
        return subprocess.run(
            [sys.executable, VERIFY_SCRIPT, jar],
            capture_output=True,
            text=True,
        )

    def assert_rejected(self, result, *expected_fragments):
        self.assertNotEqual(
            result.returncode, 0, msg="gate accepted a non-compliant jar"
        )
        for fragment in expected_fragments:
            self.assertIn(fragment, result.stdout)

    def test_valid_java_21_jar_is_accepted(self):
        jar = self.jar_path("valid-java-21.jar")
        write_jar(jar)
        result = self.run_gate(jar)
        self.assertEqual(
            result.returncode, 0, msg=result.stdout + result.stderr
        )

    def test_major_69_jar_is_rejected(self):
        jar = self.jar_path("major-69.jar")
        write_jar(jar, major=69)
        result = self.run_gate(jar)
        self.assert_rejected(result, "major", "69", "65")

    def test_api_26_jar_is_rejected(self):
        jar = self.jar_path("api-26.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace(
                'api-version: "1.21"', 'api-version: "26.3"'
            ),
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, "api-version", "26.3")

    def test_system_gson_jar_is_rejected(self):
        jar = self.jar_path("system-gson.jar")
        write_jar(jar, extra={"com/google/gson/Gson.class": class_bytes(65)})
        result = self.run_gate(jar)
        self.assert_rejected(result, "com/google/gson/")

    def test_bundled_api_jar_is_rejected(self):
        jar = self.jar_path("bundled-api.jar")
        write_jar(
            jar,
            extra={
                "org/bukkit/Bukkit.class": class_bytes(65),
                "ch/njol/skript/Skript.class": class_bytes(65),
            },
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, "org/bukkit/", "ch/njol/skript/")

    def test_missing_relocated_gson_is_rejected(self):
        jar = self.jar_path("missing-relocated-gson.jar")
        write_jar(jar, skip={RELOCATED_GSON_CLASS})
        result = self.run_gate(jar)
        self.assert_rejected(result, RELOCATED_GSON_CLASS)

    def test_missing_softdepend_skript_is_rejected(self):
        jar = self.jar_path("missing-softdepend.jar")
        write_jar(
            jar,
            plugin_yml=VALID_PLUGIN_YML.replace("softdepend: [Skript]\n", ""),
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, "softdepend", "Skript")

    def test_test_harness_classes_are_rejected(self):
        jar = self.jar_path("test-harness.jar")
        write_jar(
            jar, extra={"org/junit/jupiter/api/Test.class": class_bytes(65)}
        )
        result = self.run_gate(jar)
        self.assert_rejected(result, "org/junit/")

    def test_missing_main_class_is_rejected(self):
        jar = self.jar_path("missing-main-class.jar")
        write_jar(jar, skip={MAIN_CLASS})
        result = self.run_gate(jar)
        self.assert_rejected(result, MAIN_CLASS)


if __name__ == "__main__":
    unittest.main()
