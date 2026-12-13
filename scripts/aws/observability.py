"""Operator-owned Application Signals availability expectation record."""
from __future__ import annotations

import json
import uuid
from datetime import datetime, timezone, timedelta
from urllib.parse import urlsplit

from operations import OperationError, require

STATES = {"maintenance", "expected_up", "stopping"}


def validate_observability_outputs(outputs):
    value = outputs.get("observability")
    require(isinstance(value, dict), "Terraform observability output missing")
    require(isinstance(value.get("enabled"), bool), "observability.enabled output missing or invalid")
    require(isinstance(value.get("probe_enabled"), bool), "observability.probe_enabled output missing or invalid")
    for key in ("expectation_parameter_name", "probe_function_name", "alarm_names"):
        require(key in value, f"observability.{key} output missing")
    if value["probe_enabled"]:
        require(isinstance(value["expectation_parameter_name"], str) and value["expectation_parameter_name"], "observability expectation parameter output missing")
    return value


def _utc(value):
    if value is None:
        return None
    require(isinstance(value, str), "invalid observability expectation timestamp")
    try:
        result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise OperationError("invalid observability expectation timestamp") from exc
    require(result.tzinfo is not None, "invalid observability expectation timestamp")
    return result.astimezone(timezone.utc)


def validate_record(record, outputs, *, require_current_release=True):
    validate_observability_outputs(outputs)
    require(isinstance(record, dict) and record.get("version") == 1, "invalid observability expectation record")
    require(record.get("state") in STATES, "invalid observability expectation state")
    owner = record.get("owner")
    try:
        require(isinstance(owner, str) and str(uuid.UUID(owner)) == owner, "invalid observability expectation owner")
    except ValueError as exc:
        raise OperationError("invalid observability expectation owner") from exc
    require(record.get("account") == outputs["aws_account_id"] and record.get("region") == outputs["region"],
            "observability expectation target mismatch")
    origin = record.get("api_origin")
    if require_current_release:
        require(record.get("release") == outputs["image_release"], "observability expectation release mismatch")
        require(origin == outputs.get("edge", {}).get("api_origin"), "observability expectation origin mismatch")
    parsed = urlsplit(origin or "")
    require(parsed.scheme == "https" and parsed.hostname and not parsed.username and not parsed.password and not parsed.path and not parsed.query and not parsed.fragment, "invalid configured API origin")
    active, ends = _utc(record.get("active_from")), _utc(record.get("ends_at"))
    if record["state"] == "expected_up":
        require(active is not None and ends is not None and active < ends, "expected_up requires ordered active_from and ends_at")
    elif active is not None:
        raise OperationError("maintenance or stopping must not declare an activation time")
    if record["state"] == "maintenance":
        require(ends is None, "maintenance must not declare a lease deadline")
    return record


def write_observability_expectation(aws, outputs, *, owner, state, lease_end=None, now=None, stopped=False):
    obs = validate_observability_outputs(outputs)
    if not obs["probe_enabled"]:
        return None
    require(state in STATES, "invalid observability expectation state")
    now = now or datetime.now(timezone.utc)
    require(now.tzinfo is not None, "expectation clock must be timezone-aware")
    name = obs["expectation_parameter_name"]
    require(isinstance(name, str) and name.startswith("/"), "invalid observability expectation parameter name")
    result = aws.json(["ssm", "get-parameter", "--name", name])
    old = json.loads(result["Parameter"]["Value"])
    # A fresh rollout changes release/edge identity without transferring SSM
    # ownership to Terraform. The old state still governs safe transitions.
    validate_record(old, outputs, require_current_release=False)
    if state == "maintenance" and old.get("state") in {"expected_up", "stopping"}:
        require(stopped, "cannot clear active observability expectation before verified stop")
    ends_at = old.get("ends_at") if state == "stopping" else None
    active_from = None
    if state == "expected_up":
        deadline = _utc(lease_end)
        require(deadline is not None, "expected_up requires lease deadline")
        active = now.astimezone(timezone.utc) + timedelta(seconds=120)
        require(active < deadline, "more than 120 seconds must remain in the lease")
        active_from, ends_at = active.isoformat(), deadline.isoformat()
    body = {"version": 1, "state": state, "owner": str(owner), "release": outputs["image_release"], "account": outputs["aws_account_id"], "region": outputs["region"], "api_origin": outputs["edge"]["api_origin"], "active_from": active_from, "ends_at": ends_at}
    validate_record(body, outputs)
    aws.call(["ssm", "put-parameter", "--name", name, "--type", "String", "--overwrite", "--value", json.dumps(body, separators=(",", ":"))])
    return body
