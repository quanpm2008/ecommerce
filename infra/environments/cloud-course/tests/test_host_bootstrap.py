"""Behavioral tests of the EBS helper; every disk/system command is a fake."""

import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile
import textwrap
import unittest


TEMPLATE = Path(__file__).resolve().parents[1] / "templates" / "host-bootstrap.sh.tftpl"
UUID = "12345678-1234-1234-1234-123456789abc"
VOLUME = "vol-0123456789abcdef0"
MOUNT_PATH = "/srv/ecommerce/simulator"
FAKE_COMMAND = r'''
import json
import os
from pathlib import Path
import sys

path = Path(os.environ["FAKE_STATE"])
state = json.loads(path.read_text())
command = Path(sys.argv[0]).name
args = sys.argv[1:]
state["actions"].append([command, *args])
status = 0
output = ""
if command == "lsblk":
    if args == ["-dn", "-o", "PATH,SERIAL"]:
        if not state.get("missing"):
            output = "/dev/fake-ebs vol0123456789abcdef0\n"
    elif "TYPE" in args:
        output = state.get("layout", "disk") + "\n"
    elif "MAJ:MIN" in args:
        output = "259:7\n" if "-dnr" in args else " 259:7\n"
    else:
        raise RuntimeError(args)
elif command == "findmnt":
    if "--mountpoint" in args:
        if state.get("mounted"):
            if args[-1] == "MAJ:MIN":
                output = state.get("mounted_identity", "259:7") + "\n"
            elif args[-1] == "UUID":
                output = state.get("mounted_uuid", state.get("uuid", "")) + "\n"
            else:
                raise RuntimeError(args)
        else:
            status = 1
    else:
        output = "8:1 /\n"
        if state.get("mounted_elsewhere"):
            output += "259:7 /other\n"
        elif state.get("mounted"):
            output += state.get("mounted_identity", "259:7") + " /srv/ecommerce/simulator\n"
elif command == "blkid":
    if state.get("probe_error") is not None:
        status = state["probe_error"]
    elif state.get("filesystem"):
        output = "TYPE=" + state["filesystem"] + "\nUUID=" + state.get("uuid", "") + "\n"
    else:
        status = 2
elif command == "wipefs":
    output = json.dumps({"signatures": state.get("signatures", [])})
elif command == "blockdev":
    output = "4096\n"
elif command == "cmp":
    status = 0 if state.get("blank", False) else 1
elif command == "mkfs.ext4":
    state["filesystem"] = "ext4"
    state["uuid"] = "12345678-1234-1234-1234-123456789abc"
elif command == "mount":
    state["mounted"] = True
elif command == "tr":
    output = sys.stdin.read().replace("-", "")
elif command == "find":
    if state.get("directory_nonempty"):
        output = "/srv/ecommerce/simulator/unexpected-data\n"
elif command not in {"sleep", "mkdir", "chown", "chmod", "docker"}:
    raise RuntimeError(command)
path.write_text(json.dumps(state))
sys.stdout.write(output)
raise SystemExit(status)
'''


class HostDataMountTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.state_path = self.root / "state.json"
        self.fstab = self.root / "fstab"
        self.fstab.write_text("# isolated fixture\n")
        self.state_path.write_text(json.dumps({"actions": []}))
        fake_bin = self.root / "bin"
        fake_bin.mkdir()
        dispatcher = fake_bin / "fake-command"
        dispatcher.write_text(f"#!{sys.executable}\n" + textwrap.dedent(FAKE_COMMAND))
        dispatcher.chmod(0o755)
        for command in (
            "tr",
            "lsblk", "findmnt", "blkid", "wipefs", "blockdev", "cmp",
            "mkfs.ext4", "mount", "find", "sleep", "mkdir", "chown", "chmod", "docker",
        ):
            (fake_bin / command).symlink_to(dispatcher)
        (fake_bin / "python3").symlink_to(sys.executable)
        template = TEMPLATE.read_text()
        marker = "cat > /usr/local/sbin/ecommerce-data-mount <<'ECOMMERCE_DATA_MOUNT'\n"
        helper = template.split(marker, 1)[1].split("\nECOMMERCE_DATA_MOUNT\n", 1)[0]
        for key, value in {
            "host_key": "c", "data_volume_id": VOLUME, "data_mount_path": MOUNT_PATH,
        }.items():
            helper = helper.replace("${" + key + "}", value)
        helper = helper.replace("fstab_path=/etc/fstab", "fstab_path=" + shlex.quote(str(self.fstab)))
        self.script = self.root / "mount-helper"
        self.script.write_text(helper + "\n")
        self.env = dict(os.environ, PATH=str(fake_bin), FAKE_STATE=str(self.state_path))

    def configure(self, **values):
        state = self.state()
        state.update(values)
        self.state_path.write_text(json.dumps(state))

    def state(self):
        return json.loads(self.state_path.read_text())

    def run_helper(self, mode="mount", start_writer=False):
        command = f"/bin/bash {shlex.quote(str(self.script))} {shlex.quote(mode)}"
        if start_writer:
            command += " && docker start writer"
        return subprocess.run(
            ["/bin/bash", "-c", command], env=self.env, cwd=self.root,
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15,
        )

    def commands(self, name):
        return [action for action in self.state()["actions"] if action[0] == name]

    def assert_safely_refused(self):
        result = self.run_helper(start_writer=True)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertFalse(self.commands("mkfs.ext4"), result.stderr)
        self.assertFalse(self.commands("docker"), result.stderr)
        return result

    def test_fresh_zero_volume_is_initialized_and_uuid_mount_survives_reboot(self):
        self.configure(blank=True)
        first = self.run_helper()
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(len(self.commands("mkfs.ext4")), 1)
        self.assertIn(f"UUID={UUID} {MOUNT_PATH} ext4 ", self.fstab.read_text())
        self.assertIn(["chown", "10001:10001", "--", MOUNT_PATH], self.commands("chown"))
        self.configure(mounted=False)
        reboot = self.run_helper()
        self.assertEqual(reboot.returncode, 0, reboot.stderr)
        self.assertEqual(len(self.commands("mkfs.ext4")), 1)
        self.assertEqual(self.fstab.read_text().count(f"UUID={UUID}"), 1)
        writer = self.run_helper("check", start_writer=True)
        self.assertEqual(writer.returncode, 0, writer.stderr)
        self.assertEqual(self.commands("docker"), [["docker", "start", "writer"]])

    def test_existing_filesystem_is_preserved_without_blank_scan(self):
        self.configure(filesystem="ext4", uuid=UUID, blank=False)
        result = self.run_helper()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.commands("mkfs.ext4"))
        self.assertFalse(self.commands("cmp"))
        self.assertTrue(self.state()["mounted"])

    def test_missing_device_is_bounded_and_cannot_start_writer(self):
        self.configure(missing=True)
        self.assert_safely_refused()
        self.assertEqual(len(self.commands("sleep")), 60)

    def test_wrong_occupied_mount_is_rejected_before_format(self):
        self.configure(blank=True, mounted=True, mounted_identity="8:9")
        self.assert_safely_refused()
        self.assertFalse(self.commands("blkid"))

    def test_blkid_io_failure_never_formats(self):
        self.configure(blank=True, probe_error=4)
        self.assert_safely_refused()
        self.assertFalse(self.commands("wipefs"))

    def test_unknown_signature_never_formats(self):
        self.configure(blank=True, signatures=[{"type": "unknown", "offset": "0x0"}])
        self.assert_safely_refused()

    def test_signatureless_nonzero_data_is_not_treated_as_blank(self):
        self.configure(blank=False)
        self.assert_safely_refused()
        self.assertTrue(self.commands("cmp"))

    def test_existing_wrong_filesystem_never_formats(self):
        self.configure(filesystem="xfs", uuid=UUID)
        self.assert_safely_refused()

    def test_partitioned_volume_never_formats(self):
        self.configure(blank=True, layout="disk\npart")
        self.assert_safely_refused()

    def test_blank_replacement_cannot_overwrite_existing_fstab_identity(self):
        self.configure(blank=True)
        self.fstab.write_text(f"UUID={UUID} {MOUNT_PATH} ext4 defaults 0 2\n")
        self.assert_safely_refused()

    def test_existing_conflicting_fstab_fails_without_mounting(self):
        self.configure(filesystem="ext4", uuid=UUID)
        original = f"UUID=other {MOUNT_PATH} ext4 defaults 0 2\n"
        self.fstab.write_text(original)
        self.assert_safely_refused()
        self.assertEqual(self.fstab.read_text(), original)
        self.assertFalse(self.commands("mount"))

    def test_device_already_mounted_elsewhere_is_rejected(self):
        self.configure(filesystem="ext4", uuid=UUID, mounted_elsewhere=True)
        self.assert_safely_refused()

    def test_docker_guard_refuses_unmounted_volume_without_repairing_it(self):
        self.configure(filesystem="ext4", uuid=UUID)
        self.fstab.write_text(f"UUID={UUID} {MOUNT_PATH} ext4 defaults 0 2\n")
        result = self.run_helper("check", start_writer=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.commands("mount"))
        self.assertFalse(self.commands("docker"))
        self.assertFalse(self.commands("mkfs.ext4"))

    def test_mounted_uuid_mismatch_prevents_writer(self):
        self.configure(filesystem="ext4", uuid=UUID, mounted=True, mounted_uuid="wrong")
        self.fstab.write_text(f"UUID={UUID} {MOUNT_PATH} ext4 defaults 0 2\n")
        result = self.run_helper("check", start_writer=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.commands("docker"))
        self.assertFalse(self.commands("mkfs.ext4"))


if __name__ == "__main__":
    unittest.main()
