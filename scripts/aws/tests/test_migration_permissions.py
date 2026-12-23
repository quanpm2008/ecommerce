"""Stateful coordinator proof for the operator-approved temporary CREATE exception."""
import copy
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import deploy
import lifecycle
import operations
from scripts.aws.tests.test_deploy import outputs


class MigrationAws:
    def __init__(self, failure=None, running_service=False):
        self.failure = failure
        self.running_service = running_service
        self.permission = False
        self.started = False
        self.stopped = False
        self.marker = False
        self.events = []
        self.service_name = "payment-service"

    def bootstrap(self, aws, o, evdir, timeout, action="bootstrap", role=None):
        self.events.append(action)
        if action == "grant":
            self.permission = True
            if self.failure == "grant":
                raise operations.OperationError("grant receipt unavailable after commit")
        elif action == "revoke":
            if self.failure == "revoke":
                raise operations.OperationError("revocation unavailable")
            self.permission = False
        else:
            raise AssertionError(action)

    def json(self, args, **kwargs):
        if args[:2] == ["ecs", "describe-services"]:
            count = int(self.running_service)
            return {"services": [{"desiredCount": count, "runningCount": count, "pendingCount": 0}]}
        if args[:2] == ["ecs", "list-tasks"]:
            return {"taskArns": []}
        if args[:2] == ["ecs", "run-task"]:
            if self.service_name == "payment-service" and not self.permission:
                raise AssertionError("migration writer started without its bounded permission")
            if self.failure == "start":
                raise operations.OperationError("ECS task creation failed")
            self.started = True
            self.events.append("start")
            return {"tasks": [{"taskArn": "arn:fixture-task"}]}
        if args[:2] == ["ecs", "describe-tasks"]:
            stopped = self.stopped or self.failure == "health"
            return {"tasks": [{"lastStatus": "STOPPED" if stopped else "RUNNING",
                               "containers": [
                                   {"name": self.service_name, "healthStatus": "HEALTHY"},
                                   {"name": "cwagent", "healthStatus": "UNKNOWN"},
                                   {"name": "otel-sanitizer", "healthStatus": "UNKNOWN"},
                               ]}]}
        raise AssertionError(args)

    def call(self, args, **kwargs):
        if args[:2] == ["s3api", "put-object"]:
            self.marker = True
            self.events.append("marker")
            return "{}"
        if args[:2] == ["ecs", "stop-task"]:
            self.events.append("stop")
            if self.failure == "stop":
                raise operations.OperationError("ECS stop failed")
            self.stopped = True
            return "{}"
        raise AssertionError(args)


class MigrationPermissionTests(unittest.TestCase):
    def test_success_stops_writer_and_revokes_before_emitting_ready_receipt(self):
        aws = MigrationAws()
        with tempfile.TemporaryDirectory() as directory, patch.object(deploy, "run_bootstrap", aws.bootstrap):
            deploy.run_migration_startup(aws, outputs(), directory, "payment-service", 1)
            receipt = json.loads(Path(directory, "migration-payment-service.json").read_text())
        self.assertEqual(aws.events, ["marker", "grant", "start", "stop", "revoke"])
        self.assertFalse(aws.permission)
        self.assertTrue(aws.stopped)
        self.assertTrue(receipt["create_revoked"])
        self.assertTrue(aws.marker, "recovery gate stays until the entire deployment succeeds")

    def test_failures_attempt_revocation_and_never_emit_a_success_receipt(self):
        for failure in ("grant", "start", "health", "stop", "revoke"):
            with self.subTest(failure=failure):
                aws = MigrationAws(failure)
                with tempfile.TemporaryDirectory() as directory, patch.object(deploy, "run_bootstrap", aws.bootstrap):
                    with self.assertRaises(operations.OperationError):
                        deploy.run_migration_startup(aws, outputs(), directory, "payment-service", 1)
                    self.assertFalse(Path(directory, "migration-payment-service.json").exists())
                self.assertEqual(aws.events[-1], "revoke")
                self.assertEqual(aws.permission, failure == "revoke")
                self.assertTrue(aws.marker)

    def test_assistant_migration_needs_no_database_create_grant(self):
        aws = MigrationAws()
        aws.service_name = "assistant-service"
        with tempfile.TemporaryDirectory() as directory, patch.object(deploy, "run_bootstrap", aws.bootstrap):
            deploy.run_migration_startup(aws, outputs(), directory, "assistant-service", 1)
            receipt = json.loads(Path(directory, "migration-assistant-service.json").read_text())
        self.assertEqual(aws.events, ["marker", "start", "stop"])
        self.assertEqual(receipt["service"], "assistant-service")
        self.assertTrue(receipt["create_revoked"])

    def test_running_writer_blocks_even_the_temporary_grant(self):
        aws = MigrationAws(running_service=True)
        with tempfile.TemporaryDirectory() as directory, patch.object(deploy, "run_bootstrap", aws.bootstrap):
            with self.assertRaisesRegex(operations.OperationError, "fully stopped"):
                deploy.run_migration_startup(aws, outputs(), directory, "payment-service", 1)
        self.assertFalse(aws.permission)
        self.assertFalse(aws.started)
        self.assertFalse(aws.marker)


class DeploymentProofAws:
    def __init__(self, o, *, marker=False, orphan=False):
        self.marker = marker
        self.orphan = orphan
        self.downloaded = False
        self.document = {
            "release": o["image_release"], "account": o["aws_account_id"], "region": o["region"],
            "task_definitions": copy.deepcopy(o["ecs"]["task_definition_arns"]),
            "images": {name: {"repository": o["image_repositories"][name], "digest": digest}
                       for name, digest in o["image_digests"].items()},
        }

    def json(self, args, **kwargs):
        if args[:2] == ["s3api", "list-objects-v2"]:
            return {"Contents": [{"Key": operations.MIGRATION_MARKER}] if self.marker else []}
        if args[:2] == ["ecs", "list-tasks"]:
            return {"taskArns": ["arn:orphan"] if self.orphan else []}
        raise AssertionError(args)

    def call(self, args, **kwargs):
        if args[:2] != ["s3api", "get-object"]:
            raise AssertionError(args)
        self.downloaded = True
        Path(args[-1]).write_text(json.dumps(self.document))
        return "{}"


class DeploymentRecoveryTests(unittest.TestCase):
    def test_successful_matching_deployment_allows_restart(self):
        fixture = outputs()
        aws = DeploymentProofAws(fixture)
        lifecycle.require_deployment_ready(aws, fixture)
        self.assertTrue(aws.downloaded)

    def test_dirty_permission_marker_and_orphan_writer_block_restart(self):
        for marker, orphan in ((True, False), (False, True)):
            with self.subTest(marker=marker, orphan=orphan):
                fixture = outputs()
                aws = DeploymentProofAws(fixture, marker=marker, orphan=orphan)
                with self.assertRaises(operations.OperationError):
                    lifecycle.require_deployment_ready(aws, fixture)
                self.assertFalse(aws.downloaded)

    def test_missing_or_different_deployment_proof_blocks_restart(self):
        for field in ("release", "task_definitions", "images"):
            with self.subTest(field=field):
                fixture = outputs()
                aws = DeploymentProofAws(fixture)
                aws.document.pop(field)
                with self.assertRaisesRegex(operations.OperationError, "does not match"):
                    lifecycle.require_deployment_ready(aws, fixture)

    def test_cloudfront_restart_rejects_private_or_different_public_edge_proof(self):
        fixture = outputs()
        fixture["access_mode"] = "cloudfront"
        fixture["edge"].update({
            "api_origin": "https://d123abc.cloudfront.net", "pay_origin": "https://d123abc.cloudfront.net",
            "cloudfront_distribution_id": "E123ABC", "cloudfront_domain_name": "d123abc.cloudfront.net",
            "vpc_origin_id": "vo-123",
        })
        aws = DeploymentProofAws(fixture)
        with self.assertRaisesRegex(operations.OperationError, "does not match"):
            lifecycle.require_deployment_ready(aws, fixture)
        binding = {
            "access_mode": "cloudfront",
            "public_origins": {"api": fixture["edge"]["api_origin"], "pay": fixture["edge"]["pay_origin"]},
            "cloudfront": {key: fixture["edge"][key] for key in (
                "cloudfront_distribution_id", "cloudfront_domain_name", "vpc_origin_id")},
        }
        aws.document.update(copy.deepcopy(binding))
        lifecycle.require_deployment_ready(aws, fixture)
        aws.document["cloudfront"]["vpc_origin_id"] = "vo-other"
        with self.assertRaisesRegex(operations.OperationError, "does not match"):
            lifecycle.require_deployment_ready(aws, fixture)

    def test_api_gateway_restart_binds_immutable_api_edge_proof(self):
        fixture=outputs()
        fixture["access_mode"]="api_gateway"
        fixture["domain_name"]=None
        endpoint="https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com"
        fixture["edge"].update({
            "api_gateway_id":"ybgsjo6u0k","api_gateway_endpoint":endpoint,"api_gateway_vpc_link_id":"vpclink-1",
            "api_gateway_integration_id":"integration-1","api_gateway_stage_name":"$default",
            "api_origin":endpoint,"pay_origin":endpoint})
        aws=DeploymentProofAws(fixture)
        with self.assertRaisesRegex(operations.OperationError,"does not match"):
            lifecycle.require_deployment_ready(aws,fixture)
        binding={
            "access_mode":"api_gateway","public_origins":{"api":endpoint,"pay":endpoint},
            "api_gateway":{key:fixture["edge"][key] for key in (
                "api_gateway_id","api_gateway_endpoint","api_gateway_vpc_link_id",
                "api_gateway_integration_id","api_gateway_stage_name")}}
        aws.document.update(copy.deepcopy(binding))
        lifecycle.require_deployment_ready(aws,fixture)
        aws.document["api_gateway"]["api_gateway_integration_id"]="integration-old"
        with self.assertRaisesRegex(operations.OperationError,"does not match"):
            lifecycle.require_deployment_ready(aws,fixture)

    def test_status_cli_reports_services_without_mutation(self):
        fixture = outputs()
        fixture["edge"].update({"listener_arn": "arn:listener", "gateway_target_group_arn": "arn:gateway",
                                "simulator_target_group_arn": "arn:pay", "maintenance_priority": 1})
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            aws = root / "aws"
            aws.write_text("#!" + sys.executable + "\n" + '''import json,sys
args=sys.argv[1:]
if 'get-caller-identity' in args:
 print(json.dumps({'Account':'123456789012','Arn':'arn:aws:sts::123456789012:assumed-role/operator/session'}))
elif 'describe-services' in args:
 print(json.dumps({'services':[{'desiredCount':0,'runningCount':0,'pendingCount':0}]}))
else:
 raise SystemExit(7)
''')
            aws.chmod(0o700)
            snapshot = root / "outputs.json"
            snapshot.write_text(json.dumps({key: {"value": value} for key, value in fixture.items()}))
            env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ["PATH"])
            result = subprocess.run([sys.executable, str(Path(lifecycle.__file__)), "status", "--outputs", str(snapshot)],
                                    env=env, text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        for name in operations.KEYS:
            self.assertIn(f"{name}: desired=0 running=0 pending=0", result.stdout)


if __name__ == "__main__":
    unittest.main()
