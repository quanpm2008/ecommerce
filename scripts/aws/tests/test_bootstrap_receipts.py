"""Exercise ECS's actual task shape and delayed CloudWatch receipt visibility."""
import itertools
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from scripts.aws.tests.test_deploy import ACCOUNT, REGION, outputs
import deploy
import operations


class ReceiptAws:
    def __init__(self, proof, publish=True):
        self.proof = proof
        self.publish = publish
        self.arn = f"arn:aws:ecs:{REGION}:{ACCOUNT}:task/main/{'a' * 32}"
        self.stream = f"ecs/bootstrap/{'a' * 32}"
        self.stream_reads = 0
        self.event_reads = 0

    def json(self, args, **kwargs):
        if args[:2] == ["ecs", "run-task"]:
            return {"tasks": [{"taskArn": self.arn}]}
        if args[:2] == ["ecs", "describe-tasks"]:
            # ECS Container does not expose a logStreamName field.
            return {"tasks": [{"lastStatus": "STOPPED", "containers": [{"name": "bootstrap", "exitCode": 0}]}]}
        if args[:2] == ["logs", "describe-log-streams"]:
            if args[args.index("--log-stream-name-prefix") + 1] != self.stream:
                raise AssertionError("receipt lookup did not target the exact bootstrap task")
            self.stream_reads += 1
            return {"logStreams": [] if self.stream_reads == 1 else [{"logStreamName": self.stream}]}
        if args[:2] == ["logs", "get-log-events"]:
            if args[args.index("--log-stream-name") + 1] != self.stream:
                raise AssertionError("receipt lookup used another task's stream")
            self.event_reads += 1
            messages = ["non-JSON bootstrap output", json.dumps({"status": "ready"})]
            if self.publish and self.event_reads > 1:
                messages.append(json.dumps(self.proof))
            return {"events": [{"message": message} for message in messages]}
        raise AssertionError(args)


class BootstrapReceiptTests(unittest.TestCase):
    def test_successful_real_shape_task_waits_for_exact_receipt_for_each_action(self):
        for action in ("bootstrap", "grant", "revoke"):
            with self.subTest(action=action), tempfile.TemporaryDirectory() as directory:
                role = None if action == "bootstrap" else "payment_app"
                proof = deploy.SUCCESS_BOOTSTRAP if action == "bootstrap" else {
                    "database": "ecommerce", "migration_role": role, "create": action == "grant", "status": "ready"}
                aws = ReceiptAws(proof)
                with patch.object(deploy.time, "sleep", return_value=None):
                    deploy.run_bootstrap(aws, outputs(), directory, 10, action, role)
                filename = "database-bootstrap.json" if role is None else f"migration-{role}-{action}.json"
                receipt = json.loads(Path(directory, filename).read_text())
                self.assertEqual(receipt, {"task_arn": aws.arn, **proof})
                self.assertGreaterEqual(aws.stream_reads, 3)
                self.assertEqual(aws.event_reads, 2)

    def test_exit_zero_without_exact_receipt_times_out_without_publishing_success(self):
        aws = ReceiptAws(deploy.SUCCESS_BOOTSTRAP, publish=False)
        clock = itertools.count()
        with tempfile.TemporaryDirectory() as directory, patch.object(deploy.time, "sleep", return_value=None), patch.object(deploy.time, "monotonic", side_effect=lambda: next(clock)):
            with self.assertRaisesRegex(operations.OperationError, "exact database/permission proof"):
                deploy.run_bootstrap(aws, outputs(), directory, 3)
            self.assertFalse(Path(directory, "database-bootstrap.json").exists())


if __name__ == "__main__":
    unittest.main()
