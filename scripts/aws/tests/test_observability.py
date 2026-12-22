import json
import sys
import unittest
from datetime import datetime, timezone, timedelta
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import observability


class FakeAws:
    def __init__(self, record=None, fail=False):
        self.record, self.fail, self.calls = record, fail, []
    def json(self, args):
        self.calls.append(args)
        if self.fail: raise RuntimeError("ssm unavailable")
        if self.record is None:
            self.record = {"version": 1, "state": "maintenance", "owner": "00000000-0000-0000-0000-000000000001",
                           "release": "a"*40, "account": "123456789012", "region": "ap-southeast-1",
                           "api_origin": "https://api.example.test", "active_from": None, "ends_at": None}
        return {"Parameter": {"Value": json.dumps(self.record)}}
    def call(self, args): self.calls.append(args)


def outputs():
    return {"image_release": "a" * 40, "aws_account_id": "123456789012", "region": "ap-southeast-1",
            "edge": {"api_origin": "https://api.example.test"},
            "observability": {"enabled": True, "probe_enabled": True, "expectation_parameter_name": "/ops/expectation", "probe_function_name": "probe", "alarm_names": []}}


class ExpectationTests(unittest.TestCase):
    def test_expected_up_is_armed_before_api_and_bounded_by_original_lease(self):
        now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        lease = (now + timedelta(hours=1)).isoformat()
        aws = FakeAws()
        record = observability.write_observability_expectation(aws, outputs(), owner="00000000-0000-0000-0000-000000000001", state="expected_up", lease_end=lease, now=now)
        self.assertEqual(record["state"], "expected_up")
        self.assertEqual(datetime.fromisoformat(record["active_from"]), now + timedelta(seconds=120))
        self.assertEqual(datetime.fromisoformat(record["ends_at"]), datetime.fromisoformat(lease))
        self.assertEqual(aws.calls[-1][0:2], ["ssm", "put-parameter"])

    def test_stopping_preserves_deadline_and_monitor_read_failure_is_reportable(self):
        prior = {"version": 1, "state": "expected_up", "owner": "00000000-0000-0000-0000-000000000001", "release": "a"*40,
                 "account": "123456789012", "region": "ap-southeast-1", "api_origin": "https://api.example.test",
                 "active_from": "2026-01-01T00:02:00+00:00", "ends_at": "2026-01-01T01:00:00+00:00"}
        now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        aws = FakeAws(prior)
        result = observability.write_observability_expectation(aws, outputs(), owner="00000000-0000-0000-0000-000000000002", state="stopping", now=now)
        self.assertEqual(result["ends_at"], prior["ends_at"])
        broken = FakeAws(fail=True)
        with self.assertRaisesRegex(RuntimeError, "ssm unavailable"):
            observability.write_observability_expectation(broken, outputs(), owner="00000000-0000-0000-0000-000000000003", state="stopping", now=now)

    def test_new_release_can_refresh_only_inactive_expectation_without_stop_proof(self):
        target = outputs()
        target["image_release"] = "b" * 40
        target["edge"]["api_origin"] = "https://new-api.example.test"
        owner = "00000000-0000-0000-0000-000000000002"
        aws = FakeAws()
        update = observability.write_observability_expectation(aws, target, owner=owner, state="maintenance")
        self.assertEqual((update["release"], update["api_origin"]), ("b" * 40, "https://new-api.example.test"))
        pending_stop = {**aws.record, "state": "stopping", "ends_at": "2026-01-01T01:00:00+00:00"}
        with self.assertRaisesRegex(observability.OperationError, "verified stop"):
            observability.write_observability_expectation(FakeAws(pending_stop), target, owner=owner, state="maintenance")
        stopped = observability.write_observability_expectation(
            FakeAws(pending_stop), target, owner=owner, state="maintenance", stopped=True)
        self.assertIsNone(stopped["ends_at"])

    def test_stop_before_opening_does_not_invent_a_lease(self):
        result = observability.write_observability_expectation(
            FakeAws(), outputs(), owner="00000000-0000-0000-0000-000000000002", state="stopping")
        self.assertIsNone(result["ends_at"])

    def test_missing_observability_contract_fails_closed(self):
        with self.assertRaisesRegex(Exception, "output missing"):
            observability.validate_observability_outputs({})


class ProbeTests(unittest.TestCase):
    def test_http_probe_does_not_follow_redirect_or_accept_503(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("observability_probe", Path(__file__).resolve().parents[3] / "infra/aws/observability/probe.py")
        probe = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(probe)
        class Response:
            status = 503
            def __enter__(self): return self
            def __exit__(self, *args): pass
        class Opener:
            timeout = None
            def open(self, request, timeout):
                self.timeout = timeout
                return Response()
        opener = Opener()
        with patch.object(probe, "build_opener", return_value=opener):
            status, _ = probe._probe("https://api.example.test/api/v1/products")
        self.assertEqual(status, 503)
        self.assertEqual(opener.timeout, 3)
