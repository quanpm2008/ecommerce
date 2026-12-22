import os
from pathlib import Path
import subprocess
import tempfile
import unittest


GUARD = Path(__file__).resolve().parents[1] / "start-service.sh"


class RuntimeGuardTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="aws-runtime-guard-")
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.config = self.root / "config"
        self.config.mkdir()
        self.mountinfo = self.root / "mountinfo"
        self.writer = self.root / "writer-started"
        self.env = {
            "PATH": os.environ["PATH"],
            "CONFIGTREE_DIR": str(self.config),
            "HOST_MOUNTINFO_FILE": str(self.mountinfo),
        }

    def run_guard(self, **env):
        return subprocess.run(
            ["bash", str(GUARD), "bash", "-c", 'printf ready > "$1"', "writer", str(self.writer)],
            env=self.env | env,
            text=True,
            capture_output=True,
            timeout=3,
        )

    def assert_blocked(self, result, diagnostic):
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.writer.exists(), "writer must not start after a failed prerequisite")
        self.assertIn(diagnostic, result.stderr)
        self.assertIn("docs/plans/active/aws-ec2-terraform.md", result.stderr)

    def test_configtree_missing_empty_and_whitespace_stop_before_writer(self):
        key = "identity.token.signing-key"
        for value in (None, "", " \n\t"):
            with self.subTest(value=value):
                if value is not None:
                    (self.config / key).write_text(value)
                self.assert_blocked(self.run_guard(REQUIRED_CONFIG_KEYS=key), key)

    def test_readable_multiline_key_starts_writer_without_printing_secret(self):
        secret = "-----BEGIN PRIVATE KEY-----\nfixture-only-key\n-----END PRIVATE KEY-----\n"
        (self.config / "identity.token.signing-key").write_text(secret)
        result = self.run_guard(REQUIRED_CONFIG_KEYS="identity.token.signing-key")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.writer.read_text(), "ready")
        self.assertNotIn("fixture-only-key", result.stdout + result.stderr)

    def test_environment_missing_blank_or_whitespace_prevents_dev_fallback(self):
        for value in (None, "", " \t\n"):
            with self.subTest(value=value):
                env = {"REQUIRED_ENV_KEYS": "SIMULATOR_CREDENTIAL"}
                if value is not None:
                    env["SIMULATOR_CREDENTIAL"] = value
                self.assert_blocked(self.run_guard(**env), "SIMULATOR_CREDENTIAL")

    def test_missing_mount_table_does_not_start_writer(self):
        self.assert_blocked(self.run_guard(HOST_DATA_MOUNT="/srv/ecommerce/kafka"), "host mount table unavailable")

    def test_root_directory_wrong_path_or_tmpfs_is_not_data_filesystem(self):
        for mount in (
            "1 0 8:1 / / rw - ext4 /dev/root rw\n",
            "2 1 8:2 / /srv/ecommerce/kafka-other rw - ext4 /dev/data rw\n",
            "3 1 0:1 / /srv/ecommerce/kafka rw - tmpfs tmpfs rw\n",
        ):
            with self.subTest(mount=mount):
                self.mountinfo.write_text(mount)
                self.assert_blocked(self.run_guard(HOST_DATA_MOUNT="/srv/ecommerce/kafka"), "refusing to start writer")

    def test_exact_ext4_or_xfs_mount_allows_writer(self):
        for fs in ("ext4", "xfs"):
            with self.subTest(fs=fs):
                self.mountinfo.write_text(f"2 1 8:2 / /srv/ecommerce/kafka rw - {fs} /dev/data rw\n")
                result = self.run_guard(HOST_DATA_MOUNT="/srv/ecommerce/kafka")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.writer.read_text(), "ready")
                self.writer.unlink()

    def test_https_required_without_wildcards_or_multiple_origins(self):
        for origin in ("", "http://example.test", "https://*.example.test", "https://a.test,https://b.test", "https://a.test\n"):
            with self.subTest(origin=origin):
                result = self.run_guard(REQUIRED_HTTPS_ENV_KEYS="PUBLIC_ORIGIN", PUBLIC_ORIGIN=origin)
                self.assert_blocked(result, "HTTPS URL required for PUBLIC_ORIGIN")
        result = self.run_guard(REQUIRED_HTTPS_ENV_KEYS="PUBLIC_ORIGIN", PUBLIC_ORIGIN="https://shop.example.test")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.writer.read_text(), "ready")

    def test_exec_preserves_application_exit_status(self):
        result = subprocess.run(["bash", str(GUARD), "bash", "-c", "exit 23"], env=self.env, capture_output=True, timeout=3)
        self.assertEqual(result.returncode, 23)


if __name__ == "__main__":
    unittest.main()
