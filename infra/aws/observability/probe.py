"""Grace-gated public API probe for CloudWatch custom metrics."""
from __future__ import annotations
import json
import os
import time
from datetime import datetime, timezone
from urllib.error import HTTPError, URLError
from urllib.request import Request, build_opener, HTTPRedirectHandler
import uuid

class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _time(value):
    if value is None:
        return None
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() != timezone.utc.utcoffset(None):
        raise ValueError("expected UTC timestamp")
    return parsed


def _fetch_expectation(ssm, name):
    value = ssm.get_parameter(Name=name)["Parameter"]["Value"]
    return json.loads(value)


def _probe(url):
    started = time.monotonic()
    try:
        request = Request(url, method="GET", headers={"User-Agent": "ecommerce-operations-probe"})
        with build_opener(_NoRedirect).open(request, timeout=3) as response:
            status = response.status
        return status, (time.monotonic() - started) * 1000
    except HTTPError as exc:
        try:
            return exc.code, (time.monotonic() - started) * 1000
        finally:
            exc.close()
    except (URLError, OSError):
        return 0, (time.monotonic() - started) * 1000


def _publish(cloudwatch, samples):
    cloudwatch.put_metric_data(Namespace="Ecommerce/Operations", MetricData=[{"MetricName": name, "Value": value, "Unit": "Count", "Dimensions": [{"Name": "Environment", "Value": "cloud-course"}, {"Name": "Probe", "Value": "public-api"}]} for name, value in samples.items()])


def handler(event, context):
    import boto3
    ssm = boto3.client("ssm")
    cw = boto3.client("cloudwatch")
    name = os.environ["EXPECTATION_PARAMETER_NAME"]
    account, region, origin = os.environ["AWS_ACCOUNT_ID"], os.environ["AWS_REGION"], os.environ["API_ORIGIN"]
    release = os.environ["APP_RELEASE"]
    now = datetime.now(timezone.utc)
    try:
        rec = _fetch_expectation(ssm, name)
        if (rec.get("version") != 1 or rec.get("state") not in {"maintenance", "expected_up", "stopping"}
                or rec.get("account") != account or rec.get("region") != region or rec.get("api_origin") != origin
                or not isinstance(rec.get("owner"), str) or str(uuid.UUID(rec["owner"])) != rec["owner"].lower()
                or rec.get("release") != release):
            raise ValueError("invalid expectation")
        active, ends = _time(rec.get("active_from")), _time(rec.get("ends_at"))
        if rec["state"] == "expected_up":
            if active is None or ends is None or active >= ends:
                raise ValueError("invalid expectation")
        elif active is not None or (rec["state"] == "maintenance" and ends is not None):
            raise ValueError("invalid expectation")
    except Exception:
        _publish(cw, {"Heartbeat": 1, "ExpectedUp": 0, "ConfigError": 1})
        print(json.dumps({"category": "config_error", "release": release}))
        return {"ok": False, "category": "config_error"}
    state = rec["state"]
    expired = state == "stopping" and ends is not None and now >= ends
    if state != "expected_up" or now < active:
        samples = {"Heartbeat": 1, "ExpectedUp": 0, "Availability": 1, "Overdue": int(expired), "ConfigError": 0}
        _publish(cw, samples)
        print(json.dumps({"category": state, "release": release}))
        return {"ok": True, "category": state}
    status, elapsed = _probe(origin + "/api/v1/products")
    available = int(status == 200)
    overdue = int(now >= ends)
    _publish(cw, {"Heartbeat": 1, "ExpectedUp": 1, "Availability": available, "Overdue": overdue, "ConfigError": 0})
    print(json.dumps({"status": status, "category": "healthy" if available else "unavailable", "elapsed_ms": round(elapsed, 1), "release": release}))
    return {"ok": bool(available), "status": status, "overdue": overdue}
