#!/usr/bin/env python3
"""Shared fail-closed AWS CLI and Terraform-output helpers for the operator tools."""
from __future__ import annotations

import json
import re
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

def access_mode(outputs: dict[str, Any]) -> str:
    mode = outputs.get("access_mode", "public")
    require(mode in ("public", "ssm", "cloudfront", "api_gateway"), "access_mode must be public, ssm, cloudfront, or api_gateway")
    return mode
REGION = "ap-southeast-1"
KEYS = ("discovery-service", "gateway-service", "identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service")
SCHEMAS = ("identity", "public", "cart", "orders", "payment_service", "finance", "notification", "payment_simulator")
MIGRATION_MARKER = "operations/migration-permission.json"


class OperationError(RuntimeError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise OperationError(message)


def load_outputs(path: str) -> dict[str, Any]:
    try:
        raw = json.loads(Path(path).read_text())
        outputs = {k: v.get("value") for k, v in raw.items()}
    except (OSError, ValueError, AttributeError) as exc:
        raise OperationError("cannot read terraform output -json file") from exc
    required = ("aws_account_id", "region", "project_start_at", "project_end_at", "forecast_total_usd", "image_release", "image_digests", "ecs", "bootstrap_repository", "runtime_secret_arns", "artifacts_bucket", "hosts", "edge", "rds", "image_repositories")
    missing = [key for key in required if key not in outputs or outputs[key] is None]
    require(not missing, "Terraform outputs missing: " + ", ".join(missing))
    require(outputs["region"] == REGION, "Terraform region must be ap-southeast-1")
    require(re.fullmatch(r"[0-9]{12}", str(outputs["aws_account_id"])) is not None, "Terraform account ID is invalid")
    require(re.fullmatch(r"[0-9a-f]{40}", str(outputs["image_release"])) is not None, "image_release must be a 40-character commit SHA")
    require(isinstance(outputs["forecast_total_usd"], (int, float)) and 0 < outputs["forecast_total_usd"] <= 150, "all-in forecast must be >0 and <=150 USD")
    try:
        start = datetime.fromisoformat(str(outputs["project_start_at"]).replace("Z", "+00:00"))
        end = datetime.fromisoformat(str(outputs["project_end_at"]).replace("Z", "+00:00"))
    except ValueError as exc:
        raise OperationError("project window must contain valid UTC timestamps") from exc
    require(start.tzinfo is not None and end.tzinfo is not None and start < end, "project window must have ordered timezone-aware timestamps")
    return outputs


def lease_deadline(outputs: dict[str, Any], hours: int, now: datetime | None = None) -> str:
    require(isinstance(hours, int) and not isinstance(hours, bool) and 1 <= hours <= 168, "start requires --hours 1..168")
    forecast = outputs.get("forecast_total_usd")
    require(isinstance(forecast, (int, float)) and not isinstance(forecast, bool) and 0 < forecast <= 150, "all-in forecast must be >0 and <=150 USD")
    try:
        start = datetime.fromisoformat(str(outputs["project_start_at"]).replace("Z", "+00:00"))
        end = datetime.fromisoformat(str(outputs["project_end_at"]).replace("Z", "+00:00"))
    except (KeyError, ValueError) as exc:
        raise OperationError("project window must contain valid UTC timestamps") from exc
    now = now or datetime.now(timezone.utc)
    require(start.tzinfo is not None and end.tzinfo is not None and now.tzinfo is not None, "project window timestamps must be timezone-aware")
    deadline = now + timedelta(hours=hours)
    require(start <= now < end and deadline <= end, "requested lease is outside approved project window")
    return deadline.isoformat()


def write_lease(aws: Aws, owner: str, outputs: dict[str, Any], hours: int, ends_at: str) -> None:
    body = json.dumps({"owner": owner, "hours": hours, "release": outputs["image_release"], "ends_at": ends_at}, separators=(",", ":"))
    aws.call(["ssm", "put-parameter", "--name", "/ecommerce/cloud-course/operations/lease", "--type", "String", "--overwrite", "--value", body])


class Aws:
    def __init__(self, profile: str | None, account: str, region: str = REGION):
        require(region == REGION, "only ap-southeast-1 is permitted")
        self.profile, self.account, self.region = profile, account, region

    def call(self, args: list[str], *, timeout: int = 60, check: bool = True, input_text: str | None = None) -> str:
        cmd = ["aws", "--region", self.region]
        if self.profile:
            cmd += ["--profile", self.profile]
        cmd += args
        try:
            proc = subprocess.run(cmd, text=True, input=input_text, capture_output=True, timeout=timeout, check=False)
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise OperationError("AWS CLI unavailable or command timed out") from exc
        if check and proc.returncode:
            raise OperationError("AWS command failed: " + args[0] + (" " + args[1] if len(args) > 1 else ""))
        return proc.stdout.strip()

    def json(self, args: list[str], **kwargs: Any) -> Any:
        text = self.call(args + ["--output", "json"], **kwargs)
        try:
            return json.loads(text)
        except ValueError as exc:
            raise OperationError("AWS command returned invalid JSON") from exc

    def verify_identity(self) -> None:
        result = self.json(["sts", "get-caller-identity"])
        require(result.get("Account") == self.account, "AWS caller account does not match Terraform target")
        require(result.get("Arn", "").startswith(f"arn:aws:sts::{self.account}:"), "AWS caller identity is invalid")


def require_legacy_hosts_stopped(aws: Aws, hosts: dict[str, Any]) -> None:
    for key, host in hosts.items():
        if key == "d":
            continue
        instance = host.get("instance_id") if isinstance(host, dict) else None
        require(isinstance(instance, str) and instance.startswith("i-"), f"legacy host ID missing: {key}")
        rows = aws.json(["ec2", "describe-instances", "--instance-ids", instance]).get("Reservations", [])
        states = [item.get("State", {}).get("Name") for reservation in rows for item in reservation.get("Instances", [])]
        require(states == ["stopped"], f"legacy application host {key} must be stopped before ECS writers start")


def exact_digest_map(outputs: dict[str, Any]) -> dict[str, str]:
    digests = outputs.get("image_digests")
    require(isinstance(digests, dict) and set(digests) == set(KEYS) | {"payment-simulator"}, "image_digests must contain exactly nine services and payment-simulator")
    for name, digest in digests.items():
        require(isinstance(digest, str) and re.fullmatch(r"sha256:[0-9a-f]{64}", digest) is not None, f"invalid immutable digest for {name}")
    bootstrap = outputs.get("bootstrap_image_digest")
    require(isinstance(bootstrap, str) and re.fullmatch(r"sha256:[0-9a-f]{64}", bootstrap) is not None, "bootstrap_image_digest must be an immutable SHA-256 digest")
    return digests


def lock_acquire(aws: Aws, bucket: str) -> tuple[str, str]:
    owner = str(uuid.uuid4())
    body = json.dumps({"owner": owner, "created_at": int(time.time())}, separators=(",", ":"))
    with tempfile.TemporaryDirectory(prefix="ecommerce-lock-") as tmp:
        source = Path(tmp, "lock.json")
        source.write_text(body)
        result = aws.json(["s3api", "put-object", "--bucket", bucket, "--key", "operations/environment.lock", "--body", str(source), "--if-none-match", "*"])
    etag = result.get("ETag")
    require(isinstance(etag, str) and etag, "S3 lock response omitted ETag; refusing mutation")
    return owner, etag


def lock_release(aws: Aws, bucket: str, owner: str, etag: str) -> None:
    # A unique private temporary file makes the body available for owner check;
    # the ETag condition protects against replacement between read and delete.
    with tempfile.TemporaryDirectory(prefix="ecommerce-lock-") as tmp:
        destination = str(Path(tmp, "lock.json"))
        aws.call(["s3api", "get-object", "--bucket", bucket, "--key", "operations/environment.lock", destination])
        try:
            matches = json.loads(Path(destination).read_text()).get("owner") == owner
        except (OSError, ValueError):
            matches = False
    require(matches, "operation lock owner changed; preserving lock")
    aws.call(["s3api", "delete-object", "--bucket", bucket, "--key", "operations/environment.lock", "--if-match", etag])


def safe_json(path: str) -> dict[str, Any]:
    try:
        return json.loads(Path(path).read_text())
    except (OSError, ValueError) as exc:
        raise OperationError("invalid JSON input") from exc


def emit_error(exc: Exception) -> int:
    # Never relay subprocess stderr, which may contain credentials or payloads.
    msg = re.sub(r"(?i)(password|secret|token|credential|authorization)[^ ]*", "[redacted]", str(exc))
    print(f"operation failed: {msg}", file=sys.stderr)
    return 2
