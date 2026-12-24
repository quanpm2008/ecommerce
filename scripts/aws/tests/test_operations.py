import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import operations


class MemoryAws:
    def __init__(self):
        self.body = None
        self.calls = []

    def json(self, args, **kwargs):
        self.calls.append((args, kwargs))
        if args[0:2] == ["s3api", "put-object"]:
            self.body = Path(args[args.index("--body") + 1]).read_text()
            self.conditional = args[args.index("--if-none-match") + 1]
            return {"ETag": '"e1"'}
        raise AssertionError(args)

    def call(self, args, **kwargs):
        self.calls.append((args, kwargs))
        if args[0:2] == ["s3api", "get-object"]:
            Path(args[-1]).write_text(self.body)
            return "{}"
        if args[0:2] == ["s3api", "delete-object"]:
            self.if_match = args[args.index("--if-match") + 1]
            return "{}"
        raise AssertionError(args)


class OperationsTests(unittest.TestCase):
    def test_conditional_lock_round_trip_checks_owner_and_etag(self):
        aws = MemoryAws()
        owner, etag = operations.lock_acquire(aws, "artifacts")
        self.assertEqual(aws.conditional, "*")
        self.assertEqual(json.loads(aws.body)["owner"], owner)
        operations.lock_release(aws, "artifacts", owner, etag)
        self.assertEqual(aws.if_match, etag)

    def test_lock_release_preserves_foreign_owner(self):
        aws = MemoryAws()
        aws.body = json.dumps({"owner": "another-operator"})
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(operations.OperationError):
                operations.lock_release(aws, "artifacts", "mine", '"e1"')
        self.assertFalse(any(args[0:2] == ["s3api", "delete-object"] for args, _ in aws.calls))

    def test_output_gate_rejects_wrong_region_and_over_budget(self):
        fixture = {
            "aws_account_id": {"value": "123456789012"}, "region": {"value": operations.REGION},
            "project_start_at": {"value": "2026-01-01T00:00:00Z"}, "project_end_at": {"value": "2099-01-01T00:00:00Z"}, "forecast_total_usd": {"value": 180},
            "image_release": {"value": "a" * 40}, "image_digests": {"value": {}},
            "ecs": {"value": {}}, "bootstrap_repository": {"value": "x"},
            "runtime_secret_arns": {"value": {}}, "artifacts_bucket": {"value": "x"},
            "hosts": {"value": {}}, "edge": {"value": {}}, "rds": {"value": {}},
            "image_repositories": {"value": {}},
        }
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, "outputs.json")
            path.write_text(json.dumps(fixture))
            self.assertEqual(operations.load_outputs(str(path))["forecast_total_usd"], 180)
            fixture["forecast_total_usd"]["value"] = 180.01
            path.write_text(json.dumps(fixture))
            with self.assertRaisesRegex(operations.OperationError, "forecast"):
                operations.load_outputs(str(path))

    def test_access_mode_defaults_to_public_and_rejects_unknown_values(self):
        self.assertEqual(operations.access_mode({}),"public")
        self.assertEqual(operations.access_mode({"access_mode":"ssm"}),"ssm")
        self.assertEqual(operations.access_mode({"access_mode":"cloudfront"}),"cloudfront")
        self.assertEqual(operations.access_mode({"access_mode":"api_gateway"}),"api_gateway")
        with self.assertRaisesRegex(operations.OperationError,"public, ssm, cloudfront, or api_gateway"):
            operations.access_mode({"access_mode":"private"})

    def test_digest_map_requires_exact_ten_names_and_sha256_digests(self):
        values = {name: "sha256:" + "b" * 64 for name in operations.KEYS + ("payment-simulator",)}
        fixture = {"image_digests": values, "bootstrap_image_digest": "sha256:" + "c" * 64}
        self.assertEqual(operations.exact_digest_map(fixture), values)
        fixture["image_digests"]["gateway-service"] = "latest"
        with self.assertRaisesRegex(operations.OperationError, "invalid immutable digest"):
            operations.exact_digest_map(fixture)


if __name__ == "__main__":
    unittest.main()
