"""Execute generated host scripts against isolated CLI/storage fixtures, never AWS."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import lifecycle
import operations


CLI = r'''#!/usr/bin/env python3
import json, os, pathlib, shutil, sys
root = pathlib.Path(os.environ["KAFKA_FIXTURE"])
name = pathlib.Path(sys.argv[0]).name
a = sys.argv[1:]
if name == "sudo":
    os.execvp(a[0], a)
with (root / "cli.jsonl").open("a") as out:
    out.write(json.dumps([name, *a]) + "\n")
if name == "aws":
    if "s3" in a:
        if os.environ.get("FAIL_CLI") == "s3": sys.exit(21)
        if "--recursive" in a: sys.exit(29)  # Host role permits GetObject, not ListBucket.
        source = pathlib.Path(a[a.index("cp") + 1]).name
        target = pathlib.Path(a[a.index("cp") + 2])
        shutil.copyfile(root / "bundle" / source, target)
    elif "get-parameter" in a:
        if os.environ.get("FAIL_CLI") == "ssm": sys.exit(22)
        print(os.environ.get("CLUSTER_ID", "fixture-cluster-id"))
    else:
        sys.exit(23)
elif name == "docker":
    if a[0] == "compose" and "up" in a:
        (root / "writer").write_text("started")
    elif "kafka-broker-api-versions.sh" in " ".join(a):
        pass
    elif "kafka-topics.sh" in " ".join(a):
        topic = a[a.index("--topic") + 1]
        path = root / "topics" / topic
        if "--create" in a:
            if path.exists():
                if "--if-not-exists" not in a: sys.exit(24)
            else:
                path.write_text(json.dumps({"partitions": 3, "rf": 1, "records": [], "configs": ""}))
        elif "--describe" in a:
            t = json.loads(path.read_text())
            print(f"Topic: {topic} PartitionCount: {t['partitions']} ReplicationFactor: {t['rf']}")
        else:
            sys.exit(25)
    elif "kafka-configs.sh" in " ".join(a):
        path = root / "topics" / a[a.index("--entity-name") + 1]
        t = json.loads(path.read_text())
        if "--alter" in a:
            t["configs"] = a[a.index("--add-config") + 1]
            path.write_text(json.dumps(t))
        elif "--describe" in a:
            print(t["configs"])
        else:
            sys.exit(26)
    else:
        sys.exit(27)
else:
    sys.exit(28)
'''


class ExecutableHost:
    def __init__(self, root, *, cli_failure="", cluster_id="fixture-cluster-id", reject_ssm=False):
        self.root = root
        self.calls = []
        self.commands = []
        self.results = {}
        self.reject_ssm = reject_ssm
        self.env = dict(os.environ, KAFKA_FIXTURE=str(root), FAIL_CLI=cli_failure,
                        CLUSTER_ID=cluster_id, PATH=str(root / "bin") + os.pathsep + os.environ["PATH"])

    def json(self, args, **kwargs):
        self.calls.append(args)
        if args[:2] == ["ssm", "send-command"]:
            if self.reject_ssm:
                raise operations.OperationError("fixture SSM CLI rejected command")
            script = json.loads(args[args.index("--parameters") + 1])["commands"][0]
            # Only sandbox absolute storage/runtime roots; execute all control flow unchanged.
            for original, local in (("/opt/ecommerce", self.root / "opt"),
                                    ("/srv/ecommerce", self.root / "data"),
                                    ("/run/ecommerce", self.root / "run")):
                script = script.replace(original, str(local))
            self.commands.append(script)
            result = subprocess.run(["/bin/sh", "-c", script], env=self.env,
                                    text=True, capture_output=True, timeout=10)
            key = str(len(self.commands))
            self.last_output = result.stdout + result.stderr
            self.results[key] = {"Status": "Success" if result.returncode == 0 else "Failed"}
            return {"Command": {"CommandId": key}}
        if args[:2] == ["ssm", "get-command-invocation"]:
            return self.results[args[args.index("--command-id") + 1]]
        raise AssertionError(args)

    def call(self, args, **kwargs):
        self.calls.append(args)
        if args[:2] != ["ssm", "put-parameter"]:
            raise AssertionError(args)
        return "{}"


class KafkaRuntimeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="kafka-runtime-proof-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for name in ("bin", "bundle", "topics", "data/kafka"):
            (self.root / name).mkdir(parents=True)
        command = self.root / "bin/fixture-cli"
        command.write_text(CLI)
        command.chmod(0o755)
        for name in ("aws", "sudo", "docker"):
            (self.root / "bin" / name).symlink_to(command)
        repo = Path(__file__).resolve().parents[3]
        checksums = []
        for name in ("compose.d.yaml", "start-service.sh"):
            payload = (repo / "infra/aws" / name).read_bytes()
            (self.root / "bundle" / name).write_bytes(payload)
            checksums.append(f"{hashlib.sha256(payload).hexdigest()}  {name}\n")
        (self.root / "bundle/SHA256SUMS").write_text("".join(checksums))
        self.data = self.root / "data/kafka"
        (self.data / "meta.properties").write_text("cluster.id=fixture-cluster-id\n")
        (self.data / "segment.log").write_bytes(b"existing-kafka-records\x00\xff")
        self.outputs = {"hosts": {"d": {"instance_id": "i-fixture", "private_ip": "10.42.1.40"}},
                        "image_release": "c" * 40, "artifacts_bucket": "fixture-artifacts"}

    def assert_writer_blocked(self, **kwargs):
        before = (self.data / "segment.log").read_bytes()
        with self.assertRaises(operations.OperationError):
            lifecycle.kafka_start(ExecutableHost(self.root, **kwargs), self.outputs)
        self.assertFalse((self.root / "writer").exists())
        self.assertEqual((self.data / "segment.log").read_bytes(), before)
        self.assertEqual(list((self.root / "topics").iterdir()), [])

    def test_ssm_command_rejection_stops_before_writer(self):
        self.assert_writer_blocked(reject_ssm=True)

    def test_artifact_and_parameter_cli_failures_stop_before_writer(self):
        for failure in ("s3", "ssm"):
            with self.subTest(failure=failure):
                self.assert_writer_blocked(cli_failure=failure)
        self.assert_writer_blocked(cluster_id="")

    def test_cluster_id_mismatch_cannot_start_or_reformat_existing_data(self):
        self.assert_writer_blocked(cluster_id="different-cluster-id")
        self.assertEqual((self.data / "meta.properties").read_text(), "cluster.id=fixture-cluster-id\n")

    def test_existing_data_without_metadata_cannot_be_formatted(self):
        (self.data / "meta.properties").unlink()
        self.assert_writer_blocked()
        self.assertFalse((self.data / "meta.properties").exists())

    def test_fresh_ext4_empty_lost_found_allows_start_but_recovered_files_block_it(self):
        (self.data / "meta.properties").unlink()
        (self.data / "segment.log").unlink()
        recovered = self.data / "lost+found"
        recovered.mkdir()
        (recovered / "recovered-record").write_bytes(b"preserve")
        with self.assertRaises(operations.OperationError):
            lifecycle.kafka_start(ExecutableHost(self.root), self.outputs)
        self.assertEqual((recovered / "recovered-record").read_bytes(), b"preserve")
        self.assertFalse((self.root / "writer").exists())
        (recovered / "recovered-record").unlink()
        lifecycle.kafka_start(ExecutableHost(self.root), self.outputs)
        self.assertTrue((self.root / "writer").exists())
        self.assertFalse(recovered.exists())

    def test_topic_reuse_and_repeat_start_preserve_records(self):
        topic = self.root / "topics" / lifecycle.TOPICS[0]
        records = ["existing-event-1", "existing-event-2"]
        topic.write_text(json.dumps({"partitions": 3, "rf": 1, "records": records, "configs": ""}))
        aws = ExecutableHost(self.root)
        try:
            lifecycle.kafka_start(aws, self.outputs)
            lifecycle.kafka_start(aws, self.outputs)
        except operations.OperationError:
            self.fail(aws.last_output)
        self.assertEqual(json.loads(topic.read_text())["records"], records)
        self.assertEqual(set(path.name for path in topic.parent.iterdir()), set(lifecycle.TOPICS))
        self.assertEqual((self.data / "segment.log").read_bytes(), b"existing-kafka-records\x00\xff")
        self.assertEqual((self.root / "run/kafka.env").stat().st_mode & 0o777, 0o600)
        for path in topic.parent.iterdir():
            self.assertEqual(json.loads(path.read_text())["configs"],
                             "min.insync.replicas=1,retention.ms=604800000,retention.bytes=134217728,segment.bytes=67108864")

    def test_existing_topic_partition_or_replication_mismatch_aborts_without_changes(self):
        topic = self.root / "topics" / lifecycle.TOPICS[0]
        for partitions, rf in ((2, 1), (3, 2)):
            with self.subTest(partitions=partitions, rf=rf):
                original = {"partitions": partitions, "rf": rf, "records": ["retain-me"], "configs": "old-config"}
                topic.write_text(json.dumps(original))
                with self.assertRaisesRegex(operations.OperationError, "Kafka host command failed"):
                    lifecycle.kafka_start(ExecutableHost(self.root), self.outputs)
                self.assertEqual(json.loads(topic.read_text()), original)


if __name__ == "__main__":
    unittest.main()
