import contextlib
import importlib.util
import io
import json
import sys
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location("availability_probe", Path(__file__).resolve().parents[1] / "probe.py")
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)

ACCOUNT = "123456789012"
REGION = "ap-southeast-1"
RELEASE = "a" * 40
ORIGIN = "https://api.example.test"
NOW = datetime(2026, 12, 11, tzinfo=timezone.utc)


class ProbeMetricsTests(unittest.TestCase):
    def invoke(self, state="expected_up", status=200, *, override=None, write_error=None):
        record = {
            "version": 1, "state": state, "owner": "00000000-0000-0000-0000-000000000001",
            "release": RELEASE, "account": ACCOUNT, "region": REGION, "api_origin": ORIGIN,
            "active_from": (NOW - timedelta(minutes=1)).isoformat() if state == "expected_up" else None,
            "ends_at": (NOW + timedelta(minutes=1)).isoformat() if state == "expected_up" else None,
        }
        record.update(override or {})
        ssm = Mock()
        ssm.get_parameter.return_value = {"Parameter": {"Value": json.dumps(record)}}
        cw = Mock()
        cw.put_metric_data.side_effect = write_error
        boto3 = SimpleNamespace(client={"ssm": ssm, "cloudwatch": cw}.__getitem__)
        self.output = io.StringIO()
        self.api = Mock(return_value=(status, 1.5))
        self.cloudwatch = cw
        env = {"EXPECTATION_PARAMETER_NAME": "/ops/expectation", "AWS_ACCOUNT_ID": ACCOUNT,
               "AWS_REGION": REGION, "APP_RELEASE": RELEASE, "API_ORIGIN": ORIGIN}
        with patch.dict(sys.modules, {"boto3": boto3}), patch.dict(probe.os.environ, env, clear=True), \
                patch.object(probe, "datetime") as clock, patch.object(probe, "_probe", self.api), \
                contextlib.redirect_stdout(self.output):
            clock.now.return_value = NOW
            clock.fromisoformat.side_effect = datetime.fromisoformat
            probe.handler({}, None)
        call = cw.put_metric_data.call_args.kwargs
        self.assertEqual(call["Namespace"], "Ecommerce/Operations")
        return {point["MetricName"]: point["Value"] for point in call["MetricData"]}

    def test_maintenance_and_grace_do_not_probe_but_outage_after_grace_breaches(self):
        for state, override in [("maintenance", None), ("expected_up", {"active_from": (NOW + timedelta(seconds=10)).isoformat()})]:
            with self.subTest(state=state):
                metrics = self.invoke(state, 503, override=override)
                self.api.assert_not_called()
                self.assertEqual((metrics["ExpectedUp"], metrics["Availability"]), (0, 1))
        metrics = self.invoke(status=503)
        self.api.assert_called_once_with(ORIGIN + "/api/v1/products")
        self.assertEqual((metrics["ExpectedUp"], metrics["Availability"]), (1, 0))

    def test_only_200_counts_as_available_and_expiry_keeps_probing(self):
        for status in (200, 301, 503, 0):
            with self.subTest(status=status):
                result = self.invoke(status=status, override={"ends_at": NOW.isoformat()})
                self.assertEqual((result["Availability"], result["Overdue"], result["ExpectedUp"]), (int(status == 200), 1, 1))
        metrics = self.invoke("stopping", override={"ends_at": NOW.isoformat()})
        self.api.assert_not_called()
        self.assertEqual((metrics["Overdue"], metrics["ExpectedUp"]), (1, 0))

    def test_wrong_target_or_invalid_time_only_reports_monitor_configuration_error(self):
        for override in ({"api_origin": "https://private-marker.example.test"}, {"active_from": "2026-12-11T00:00:00"}):
            with self.subTest(override=override):
                result = self.invoke(override=override)
                self.api.assert_not_called()
                self.assertEqual(result, {"Heartbeat": 1, "ExpectedUp": 0, "ConfigError": 1})
                self.assertNotIn("private-marker", self.output.getvalue())

    def test_publish_failure_is_not_reported_as_success(self):
        with self.assertRaisesRegex(RuntimeError, "cloudwatch unavailable"):
            self.invoke(write_error=RuntimeError("cloudwatch unavailable"))
        self.assertEqual(self.output.getvalue(), "")
        self.cloudwatch.put_metric_data.assert_called_once()
