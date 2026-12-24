#!/usr/bin/env python3
"""Rolling deploy of one commit's tested images to the ECS services that are already running (deploy.yml).

For each service whose code changed since the release it runs now: copy the image build.yml tested from GHCR to ECR
(unchanged, same digest), register a copy of the running task definition with only the image and the release number
replaced, update the service and wait. Then the smoke test through CloudFront. Any failure puts every service this run
touched back on its previous task definition.

It stops before changing anything when:
  - another operation holds the environment lock (scripts/aws/deploy.py and lifecycle.py use the same one),
  - the system is switched off, does not answer, or is still deploying or scaling after ten minutes,
  - the release brings new database migrations (Flyway runs them at startup and a rollback does not undo them) and
    --allow-migrations is not given,
  - an image was built without the OpenTelemetry agent its task definition loads.

--rollback undoes the last run instead: every service it updated goes back to the task definition it had before. Each
revision carries that in two Docker labels, so nothing else has to remember it. The database is left as it is.

--services redis-config applies only the Redis runtime settings to the current Identity and Product images.
--services catalog-warmup rolls out Product card caching and Gateway startup warm-up on 1 vCPU with their images.
--services gateway-load-test deploys only Gateway without IP throttling. Use gateway-protected to restore it.
It does not apply Terraform, and Terraform leaves the running revision alone (ignore_changes in ecs.tf). Other new environment
variables, secrets or start scripts of a release are therefore not deployed here; the plan prints a warning when those
files changed. They need a Terraform apply and scripts/aws/deploy.py.

Needs: git history with both commits, AWS credentials, docker with buildx, bash and curl. Standard library only.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts" / "aws"))
from operations import KEYS, MIGRATION_MARKER, REGION, Aws, OperationError, lock_acquire, lock_release, require  # noqa: E402

ACCOUNT = "682872380618"
CLUSTER = "ecommerce-cloud-course"
ARTIFACTS_BUCKET = f"ecommerce-artifacts-{ACCOUNT}-{REGION}"
ECR = f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com"
ECR_PREFIX = "ecommerce/cloud-course"
# Finance's out-of-band wallet fix has the same migrations as its base commit.
# Keep its release distinct for change detection and rollback.
WALLET_RELEASE = "wallet-name-cd3ad902-071331"
WALLET_IMAGE = f"{ECR}/{ECR_PREFIX}/finance-service@sha256:542f67fd6b43568e99c3d4d74004d5a64621dd80bc0abe90aaaaf27045970f3a"
WALLET_BASE = "cd3ad9023bf88876c4e32a954fb665efdf01fdcf"
API_ORIGIN = "https://d3ovydgp2s4zbn.cloudfront.net"
AGENT_LABEL = "ecommerce.adot-version"  # set by build.yml
# On the service's container in every revision this script registers: what --rollback needs.
PREVIOUS_LABEL = "ecommerce.cd-previous"  # the task definition it replaced
RUN_LABEL = "ecommerce.cd-run"            # when that run started (UTC, sortable): equal for all services of one run

# Same order as scripts/aws/deploy.py: the registry first, the gateway last.
ORDER = tuple(service for service in KEYS if service != "gateway-service") + ("gateway-service",)
# Files Terraform puts into the task definitions: a change here needs a Terraform apply, not only a new image.
TERRAFORM_INPUTS = ("infra/aws/fargate-services.json.tftpl", "infra/aws/fargate-entrypoint.sh",
                    "infra/aws/start-service.sh", "infra/environments/cloud-course/ecs.tf")
# describe-task-definition returns these, register-task-definition refuses them.
READ_ONLY_FIELDS = ("taskDefinitionArn", "revision", "status", "requiresAttributes", "compatibilities",
                    "registeredAt", "registeredBy", "deregisteredAt")
POLL_SECONDS = 10
STEADY_SECONDS = 600  # auto scaling may be adding a task when a run starts, and a task takes up to five minutes to start


def log(message: str) -> None:
    print(message, flush=True)


class Cli(Aws):
    """operations.Aws, with the AWS CLI's own error text (it names the missing permission)."""

    def call(self, args, *, timeout=60, check=True, input_text=None):
        command = ["aws", "--region", self.region, *args]
        try:
            proc = subprocess.run(command, text=True, input=input_text, capture_output=True, timeout=timeout, check=False)
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise OperationError(f"AWS CLI unavailable or timed out: {' '.join(args[:2])}") from exc
        if check and proc.returncode:
            raise OperationError(f"aws {' '.join(args[:2])}: {proc.stderr.strip()[-600:]}")
        return proc.stdout.strip()


def run(command, *, input_text=None, timeout=900) -> str:
    try:
        proc = subprocess.run(command, text=True, input=input_text, capture_output=True, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise OperationError(f"{command[0]} unavailable or timed out") from exc
    require(proc.returncode == 0, f"{' '.join(command[:4])}: {proc.stderr.strip()[-600:]}")
    return proc.stdout.strip()


# ---------------------------------------------------------------------------------------------------------------------
# What changed (git)

def source_dirs(service: str) -> list[str]:
    return [service]


def git_diff(old: str, new: str, paths) -> list[str]:
    out = run(["git", "-C", str(ROOT), "diff", "--name-only", old, new, "--", *paths])
    return out.splitlines()


def commit_known(sha: str) -> bool:
    return subprocess.run(["git", "-C", str(ROOT), "cat-file", "-e", f"{sha}^{{commit}}"],
                          capture_output=True, check=False).returncode == 0


def image_changed(old: str, new: str, service: str) -> bool:
    if old == WALLET_RELEASE or not commit_known(old):
        return True
    paths = [f"{d}/{part}" for d in source_dirs(service) for part in ("src/main", "pom.xml", "Dockerfile")]
    return bool(git_diff(old, new, paths))


def migrations_between(old: str, new: str, service: str) -> list[str]:
    if old == WALLET_RELEASE:
        old = WALLET_BASE
    if not commit_known(old):
        return [f"{service}: commit đang chạy {old[:7]} không có trong git, không biết có migration mới hay không"]
    return git_diff(old, new, [f"{d}/src/main/resources/db/migration" for d in source_dirs(service)])


# ---------------------------------------------------------------------------------------------------------------------
# Task definitions

def app_containers(definition: dict) -> list[str]:
    """The containers built from this repository (the OpenTelemetry collectors keep their image)."""
    names = set(KEYS)
    return [c["name"] for c in definition["containerDefinitions"] if c["name"] in names]


def running_release(definition: dict, service: str) -> str:
    container = next(c for c in definition["containerDefinitions"] if c["name"] == service)
    release = next((e["value"] for e in container.get("environment", []) if e["name"] == "APP_RELEASE"), "")
    if service == "finance-service" and release == WALLET_RELEASE and container["image"] == WALLET_IMAGE:
        return release
    require(re.fullmatch(r"[0-9a-f]{40}", release) is not None, f"{service}: APP_RELEASE is not a commit SHA")
    return release


def next_definition(definition: dict, images: dict[str, str], release: str) -> dict:
    """A copy of the running task definition with only the images and the release number replaced."""
    result = {k: v for k, v in json.loads(json.dumps(definition)).items() if k not in READ_ONLY_FIELDS}
    for container in result["containerDefinitions"]:
        if container["name"] not in images:
            continue
        container["image"] = images[container["name"]]
        for item in container.get("environment", []):
            if item["name"] == "APP_RELEASE":
                item["value"] = release
            elif item["name"] == "OTEL_RESOURCE_ATTRIBUTES":
                item["value"] = re.sub(r"service\.version=[^,]*", f"service.version={release}", item["value"])
    return result


def cd_labels(definition: dict, service: str) -> dict[str, str]:
    container = next(c for c in definition["containerDefinitions"] if c["name"] == service)
    return container.setdefault("dockerLabels", {})


# ---------------------------------------------------------------------------------------------------------------------
# Images

def ecr_tag(release: str) -> str:
    # Not the bare SHA: that tag belongs to scripts/aws/release.sh, which could not push it again (immutable tags).
    return f"cd-{release}"


def ecr_digest(aws, container: str, release: str, *, check: bool) -> str:
    digest = aws.call(["ecr", "describe-images", "--repository-name", f"{ECR_PREFIX}/{container}", "--image-ids",
                       f"imageTag={ecr_tag(release)}", "--query", "imageDetails[0].imageDigest", "--output", "text"], check=check)
    return digest if re.fullmatch(r"sha256:[0-9a-f]{64}", digest) else ""


def publish_image(aws, registry: str, container: str, release: str, needs_agent: bool) -> str:
    """Returns the ECR image by digest. ECR tags are immutable, so a re-run reuses what an earlier run pushed."""
    target = f"{ECR}/{ECR_PREFIX}/{container}"
    digest = ecr_digest(aws, container, release, check=False)
    if digest:
        log(f"  {container}: đã có trên ECR")
        return f"{target}@{digest}"
    source = f"{registry}/{container}:sha-{release[:7]}"
    if needs_agent:
        config = json.loads(run(["docker", "buildx", "imagetools", "inspect", source, "--format", "{{json .Image}}"]))
        labels = (config.get("config") or {}).get("Labels") or {}
        require(bool(labels.get(AGENT_LABEL)), f"{source} was built without the OpenTelemetry agent (no {AGENT_LABEL} "
                "label): the container could not start on ECS. Deploy a commit built by the current build.yml")
    expected = run(["docker", "buildx", "imagetools", "inspect", source, "--format", "{{.Manifest.Digest}}"])
    # Registry to registry, without rebuilding: --prefer-index=false keeps the tested manifest byte for byte.
    run(["docker", "buildx", "imagetools", "create", "--prefer-index=false", "--tag", f"{target}:{ecr_tag(release)}", source])
    digest = ecr_digest(aws, container, release, check=True)
    require(digest == expected, f"{container}: ECR has {digest or 'no digest'}, GHCR has {expected}")
    log(f"  {container}: đã đẩy lên ECR")
    return f"{target}@{digest}"


# ---------------------------------------------------------------------------------------------------------------------
# ECS

def describe(aws, service: str) -> dict:
    rows = aws.json(["ecs", "describe-services", "--cluster", CLUSTER, "--services", service]).get("services", [])
    require(len(rows) == 1 and rows[0].get("status") == "ACTIVE", f"ECS service missing: {service}")
    return rows[0]


def require_steady(row: dict, service: str) -> None:
    require(row["desiredCount"] > 0, f"{service} đang tắt (desired 0): hệ thống phải được bật trước khi deploy")
    require(row["runningCount"] == row["desiredCount"] and len(row["deployments"]) == 1,
            f"{service} chưa ổn định ({row['runningCount']}/{row['desiredCount']} task, {len(row['deployments'])} deployment)")


def wait_steady(aws, service: str, deadline: float) -> dict:
    while True:
        row = describe(aws, service)
        try:
            require_steady(row, service)
            return row
        except OperationError as exc:
            if row["desiredCount"] == 0 or time.monotonic() >= deadline:
                raise
            log(f"  chờ: {exc}")
        time.sleep(POLL_SECONDS)


def register(aws, definition: dict) -> str:
    with tempfile.TemporaryDirectory(prefix="ecs-deploy-") as tmp:
        source = Path(tmp, "task-definition.json")
        source.write_text(json.dumps(definition), encoding="utf-8")
        return aws.json(["ecs", "register-task-definition", "--cli-input-json",
                         f"file://{source}"])["taskDefinition"]["taskDefinitionArn"]


def registered(aws, arn: str, definition: dict) -> str:
    """This task definition, or a copy when it was deregistered (a Terraform apply can do that): ECS starts only
    registered ones."""
    return arn if definition["status"] == "ACTIVE" else register(aws, next_definition(definition, {}, ""))


def update_and_wait(aws, service: str, definition_arn: str, timeout: int) -> None:
    """Waits for this task definition to be the one running. `aws ecs wait services-stable` is not enough: after the
    circuit breaker rolls back, the service is stable again, on the old one."""
    aws.json(["ecs", "update-service", "--cluster", CLUSTER, "--service", service, "--task-definition", definition_arn])
    deadline = time.monotonic() + timeout
    while True:
        row = describe(aws, service)
        ours = next((d for d in row["deployments"] if d["taskDefinition"] == definition_arn), None)
        if ours is None or ours.get("rolloutState") == "FAILED":
            reason = (ours or {}).get("rolloutStateReason") or "circuit breaker đã quay về bản cũ"
            raise OperationError(f"{service}: task mới không chạy được ({reason})")
        if (ours["status"] == "PRIMARY" and ours.get("rolloutState") == "COMPLETED"
                and len(row["deployments"]) == 1 and row["runningCount"] == row["desiredCount"]):
            return
        require(time.monotonic() < deadline, f"{service}: chưa ổn định sau {timeout} giây")
        time.sleep(POLL_SECONDS)


def rollback(aws, touched: list[tuple[str, str]], timeout: int) -> list[str]:
    """Newest first. Goes on after an error, so one service cannot keep the others on the new release."""
    failed = []
    for service, previous in reversed(touched):
        log(f"Rollback {service} -> {previous.rsplit('/', 1)[-1]}")
        try:
            update_and_wait(aws, service, previous, timeout)
        except OperationError as exc:
            log(f"  rollback lỗi: {exc}")
            failed.append(service)
    return failed


# ---------------------------------------------------------------------------------------------------------------------
# Checks and the run itself

def api_answers(origin: str) -> bool:
    try:
        with urllib.request.urlopen(f"{origin}/api/v1/categories", timeout=20) as response:
            return response.status == 200
    except (urllib.error.URLError, TimeoutError):
        return False


def smoke_test(origin: str) -> None:
    proc = subprocess.run(["bash", str(ROOT / "deploy" / "smoke-test.sh"), origin, "public"], check=False)
    require(proc.returncode == 0, "smoke test qua CloudFront lỗi")


REDIS_SERVICES = ("identity-service", "product-service")


def _redis_definition(definition: dict, service: str, release: str) -> dict:
    host = os.environ.get("REDIS_PRIMARY_ENDPOINT", "")
    require(re.fullmatch(r"(?:master\.)?ecommerce-cloud-course-redis\.[a-z0-9]+(?:\.0001)?\.apse1\.cache\.amazonaws\.com", host),
            "Set production REDIS_PRIMARY_ENDPOINT to the Terraform Redis primary endpoint")
    result = next_definition(definition, {}, "")
    app = next(c for c in result["containerDefinitions"] if c["name"] == service)
    env = {item["name"]: item["value"] for item in app["environment"]}
    key = "spring.data.redis.password"
    secret = "CONFIG_SECRET_SPRING_DATA_REDIS_PASSWORD"
    require("CONFIGTREE_MAPPING" in env and app.get("entryPoint") == ["/bin/bash", "-c"],
            f"{service}: expected Fargate configtree runtime")
    entrypoint = run(["git", "show", f"{release}:infra/aws/fargate-entrypoint.sh"])
    require("CACHE_REDIS_ENABLED" in entrypoint, f"{service}: release lacks Redis support")
    app["command"][0] = entrypoint + "\n"
    mapping = json.loads(env["CONFIGTREE_MAPPING"])
    mapping[key] = secret
    env.update(CONFIGTREE_MAPPING=json.dumps(mapping, separators=(",", ":"), sort_keys=True),
               CACHE_REDIS_ENABLED="true", SPRING_DATA_REDIS_HOST=host,
               SPRING_DATA_REDIS_USERNAME=service, SPRING_DATA_REDIS_SSL_ENABLED="true")
    app["environment"] = [{"name": name, "value": value} for name, value in env.items()]
    arn = f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/{ECR_PREFIX}/services/{service}/{key}"
    app["secrets"] = [s for s in app["secrets"] if s["name"] != secret] + [{"name": secret, "valueFrom": arn}]
    return result


GATEWAY_MODES = ("gateway-load-test", "gateway-protected")
PRODUCT_CAPACITY = "product-capacity"
PRODUCT_CAPACITY_ENV = {
    "PRODUCT_WARMUP_ENABLED": "true",
    "SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE": "15",
    "SPRING_DATASOURCE_HIKARI_MINIMUMIDLE": "5",
    "SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT": "3000",
    "PRODUCT_DB_REQUIRED_SLOTS": "150",
}


def _product_capacity_definition(definition: dict) -> dict:
    app = next(c for c in definition["containerDefinitions"] if c["name"] == "product-service")
    env = {item["name"]: item["value"] for item in app["environment"]}
    require(env.get("APP_ENVIRONMENT") == "cloud-course", "product-capacity is limited to cloud-course")
    require((definition.get("cpu"), definition.get("memory")) == ("512", "3072"),
            "product-capacity requires the existing 0.5 vCPU / 3 GiB Product task")
    sidecars = [c for c in definition["containerDefinitions"] if c is not app]
    require({c["name"] for c in sidecars} == {"cwagent", "otel-sanitizer"} and len(sidecars) == 2
            and all(c.get("memory") == 512 for c in sidecars),
            "product-capacity requires exactly two unchanged 512 MiB sidecars")
    require(app.get("memory") == 2048 and app.get("stopTimeout") == 60 and
            app.get("healthCheck", {}).get("command") == ["CMD-SHELL", "curl -fsS http://127.0.0.1:8087/actuator/health || exit 1"],
            "unexpected Product memory, stop timeout or health check")
    result = next_definition(definition, {}, "")
    product = next(c for c in result["containerDefinitions"] if c["name"] == "product-service")
    product["memory"] = 3072
    product["stopTimeout"] = 120
    product["healthCheck"]["command"] = ["CMD-SHELL", "curl -fsS http://127.0.0.1:8087/actuator/health/liveness || exit 1"]
    # Spring interprets CONNECTION_TIMEOUT as connection.timeout and calls getConnection()
    # while binding the pool, sealing it before schema and sizing are configured.
    for suffix in ("MAXIMUM_POOL_SIZE", "MINIMUM_IDLE", "CONNECTION_TIMEOUT"):
        env.pop("SPRING_DATASOURCE_HIKARI_" + suffix, None)
    env.update(PRODUCT_CAPACITY_ENV)
    product["environment"] = [{"name": name, "value": value} for name, value in env.items()]
    result["cpu"] = "2048"
    result["memory"] = "4096"
    return result


CATALOG_WARMUP = {
    "product-service": {"PRODUCT_INVENTORY_CACHE_ENABLED": "true", "PRODUCT_INVENTORY_CACHE_TTL_MS": "5000",
                        "PRODUCT_INVENTORY_CACHE_INCLUDE_DETAIL": "false"},
    "gateway-service": {"GATEWAY_WARMUP_ENABLED": "true"},
}


def _gateway_profile(definition: dict, mode: str) -> None:
    app = next(c for c in definition["containerDefinitions"] if c["name"] == "gateway-service")
    env = {item["name"]: item["value"] for item in app["environment"]}
    profiles = [p.strip() for p in env.get("SPRING_PROFILES_INCLUDE", "").split(",")
                if p.strip() and p.strip() != "gateway-load-test"]
    if mode == "gateway-load-test":
        profiles.append(mode)
    env["SPRING_PROFILES_INCLUDE"] = ",".join(profiles)
    app["environment"] = [{"name": name, "value": value} for name, value in env.items()]


def make_plan(aws, requested: str, release: str) -> list[dict]:
    if requested in GATEWAY_MODES:
        names = ["gateway-service"]
    elif requested == "catalog-warmup":
        names = list(CATALOG_WARMUP)
    elif requested not in ("changed", "all", "redis-config", PRODUCT_CAPACITY):
        names = [s.strip() for s in requested.split(",") if s.strip()]
        unknown = sorted(set(names) - set(ORDER))
        require(bool(names) and not unknown, f"unknown services: {', '.join(unknown) or '(none given)'}")
    plan = []
    deadline = time.monotonic() + STEADY_SECONDS
    for service in ORDER:
        row = wait_steady(aws, service, deadline)  # also the ones not deployed: they call each other
        definition = aws.json(["ecs", "describe-task-definition", "--task-definition", row["taskDefinition"]])["taskDefinition"]
        old = running_release(definition, service)
        if requested == "redis-config":
            if service in REDIS_SERVICES:
                require(old == release, f"{service}: redis-config requires the running commit {old}")
                plan.append({"service": service, "previous": row["taskDefinition"], "definition": definition,
                             "old": old, "migrations": [], "next": _redis_definition(definition, service, release)})
            continue
        if requested == PRODUCT_CAPACITY:
            if service == "product-service":
                next_definition_for_capacity = _product_capacity_definition(definition)
                log("Product cloud-course capacity: task 2048 CPU/4096 MiB, app 3072 MiB, two 512 MiB sidecars, "
                    f"liveness probe, stopTimeout=120, {PRODUCT_CAPACITY_ENV}")
                plan.append({"service": service, "previous": row["taskDefinition"], "definition": definition,
                             "old": old, "migrations": migrations_between(old, release, service),
                             "next": next_definition_for_capacity})
            continue
        if requested == "changed":
            picked = image_changed(old, release, service)
        else:
            picked = requested == "all" or service in names
        if picked and (old != release or requested in GATEWAY_MODES or requested == "catalog-warmup"):
            if requested == "catalog-warmup":
                app = next(c for c in definition["containerDefinitions"] if c["name"] == service)
                env = {e["name"]: e["value"] for e in app["environment"]}
                require(env.get("APP_ENVIRONMENT") == "cloud-course", "catalog-warmup requires cloud-course")
                if service == "product-service":
                    require(env.get("CACHE_REDIS_ENABLED") == "true", "Product Redis must already be enabled")
                else:
                    require(definition["memory"] == "2048" and definition["cpu"] in ("512", "1024"),
                            "Expected 2 GiB Gateway with 0.5 or 1 vCPU")
                    log(f"Gateway CPU: {definition['cpu']} -> 1024 units, memory unchanged")
                log(f"{service}: {CATALOG_WARMUP[service]}")
            if requested in GATEWAY_MODES:
                app = next(c for c in definition["containerDefinitions"] if c["name"] == service)
                require({"name": "APP_ENVIRONMENT", "value": "cloud-course"} in app["environment"],
                        "Gateway load test is limited to cloud-course")
            plan.append({"service": service, "previous": row["taskDefinition"], "definition": definition, "old": old,
                         "migrations": migrations_between(old, release, service)})
    return plan


def make_rollback_plan(aws) -> list[dict]:
    """The services of the last run. Not required to be steady: a release that keeps crashing is a reason to go back."""
    rows = {}
    for service in ORDER:
        row = describe(aws, service)
        require(row["desiredCount"] > 0, f"{service} đang tắt (desired 0): hệ thống phải được bật trước khi rollback")
        rows[service] = aws.json(["ecs", "describe-task-definition", "--task-definition", row["taskDefinition"]])["taskDefinition"]
    last = max(cd_labels(definition, service).get(RUN_LABEL, "") for service, definition in rows.items())
    require(bool(last), "không có service nào đang chạy bản do CD deploy (có ghi bản trước): không có gì để rollback")
    plan = []
    for service, definition in rows.items():
        labels = cd_labels(definition, service)
        if labels.get(RUN_LABEL) != last:
            continue
        target = aws.json(["ecs", "describe-task-definition", "--task-definition", labels[PREVIOUS_LABEL]])["taskDefinition"]
        old, new = running_release(definition, service), running_release(target, service)
        plan.append({"service": service, "target": labels[PREVIOUS_LABEL], "definition": target, "old": old, "new": new,
                     "migrations": migrations_between(new, old, service)})
    return plan


def undo_last_run(aws, args, result: dict) -> None:
    plan = make_rollback_plan(aws)
    result["services"] = [item["service"] for item in plan]
    result["changes"] = [f"{item['service']}: {item['old'][:7]} → {item['new'][:7]}" for item in plan]
    result["migrations"] = [m for item in plan for m in item["migrations"]]
    log("Kế hoạch rollback lần deploy gần nhất:")
    for item, change in zip(plan, result["changes"]):
        log(f"  {change}" + "".join(f"\n    migration vẫn ở lại database: {m}" for m in item["migrations"]))
    if args.dry_run:
        result["note"] = "chạy thử, không thay đổi gì trên AWS"
        return
    require_no_unfinished_migration(aws)
    failed = rollback(aws, [(item["service"], registered(aws, item["target"], item["definition"])) for item in plan], args.timeout)
    result["rollback"] = "failed" if failed else "done"
    result["rollback_failed"] = failed
    require(not failed, f"không đưa được về bản trước: {', '.join(failed)}")
    smoke_test(args.api_origin)


def require_no_unfinished_migration(aws) -> None:
    markers = aws.json(["s3api", "list-objects-v2", "--bucket", ARTIFACTS_BUCKET, "--prefix", MIGRATION_MARKER, "--max-keys", "1"])
    require(not markers.get("Contents"), "scripts/aws/deploy.py chưa hoàn tất một lần migration: xử lý xong rồi mới deploy")


def print_plan(plan: list[dict], release: str) -> list[str]:
    """Returns the Terraform files that changed, for the Discord message."""
    log(f"Kế hoạch deploy {release[:7]}:")
    for item in plan:
        log(f"  {item['service']}: {item['old'][:7]} -> {release[:7]}" + "".join(f"\n    migration mới: {m}" for m in item["migrations"]))
    files = set()
    bases = {WALLET_BASE if item["old"] == WALLET_RELEASE else item["old"] for item in plan}
    for old in sorted(base for base in bases if commit_known(base)):
        changed = git_diff(old, release, TERRAFORM_INPUTS)
        if changed:
            files.update(changed)
            log(f"::warning::Cấu hình Terraform đổi từ {old[:7]} ({', '.join(changed)}): CD không áp dụng "
                "phần này, cần terraform apply rồi scripts/aws/deploy.py.")
    return sorted(files)


def deploy(aws, args, result: dict) -> None:
    plan = make_plan(aws, args.services, args.release)
    result["services"] = [item["service"] for item in plan]
    if not plan:
        log("Không có service nào cần deploy.")
        result["note"] = "không có service nào thay đổi"
        return
    redis_only = args.services == "redis-config"
    if redis_only:
        result["changes"] = [f"{item['service']}: Redis TLS, giữ image {args.release[:7]}" for item in plan]
        for change in result["changes"]:
            log(change)
    else:
        result["changes"] = [f"{item['service']}: {item['old'][:7]} → {args.release[:7]}" for item in plan]
        result["config_changed"] = print_plan(plan, args.release)
        if args.services in GATEWAY_MODES:
            result["changes"][0] += f" ({args.services})"
            log(f"Gateway cloud-course: {args.services}")
        elif args.services == PRODUCT_CAPACITY:
            result["changes"][0] += " (task CPU 2048, memory 4096 MiB; app 3072 MiB)"
    blocked = [item["service"] for item in plan if item["migrations"]]
    result["migrations"] = [m for item in plan for m in item["migrations"]]
    if args.dry_run:
        result["note"] = "chạy thử, không thay đổi gì trên AWS"
        if blocked and not args.allow_migrations:
            result["blocked"] = True
            log(f"::warning::Deploy thật sẽ dừng vì migration mới ở: {', '.join(blocked)} (trừ khi bật allow_migrations).")
        return
    require(not blocked or args.allow_migrations, f"có migration mới ở {', '.join(blocked)}: rollback không hoàn tác "
            "được. Kiểm tra migration rồi chạy lại với allow_migrations")
    require_no_unfinished_migration(aws)
    require(api_answers(args.api_origin), f"{args.api_origin} không trả lời trước khi deploy: hệ thống đang lỗi hoặc bảo trì")

    if not redis_only:
        log("Đưa image lên ECR:")
        password = aws.call(["ecr", "get-login-password"])
        run(["docker", "login", "--username", "AWS", "--password-stdin", ECR], input_text=password)
        for item in plan:
            containers = {c["name"]: c for c in item["definition"]["containerDefinitions"]}
            images = {name: publish_image(aws, args.registry, name, args.release,
                                          any("-javaagent:" in part for part in containers[name].get("command", [])))
                      for name in app_containers(item["definition"])}
            item["next"] = next_definition(item.get("next", item["definition"]), images, args.release)
            if args.services == "catalog-warmup":
                app = next(c for c in item["next"]["containerDefinitions"] if c["name"] == item["service"])
                env = {e["name"]: e["value"] for e in app["environment"]}
                env.update(CATALOG_WARMUP[item["service"]])
                if item["service"] == "gateway-service":
                    item["next"]["cpu"] = "1024"
                app["environment"] = [{"name": name, "value": value} for name, value in env.items()]
            if args.services in GATEWAY_MODES:
                _gateway_profile(item["next"], args.services)

    started = time.monotonic()
    stamp = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    touched: list[tuple[str, str]] = []
    try:
        for item in plan:
            # Rolling back takes about as long as deploying did. The job stops after 175 minutes (deploy.yml), so with
            # 75 here, one last service that takes all of --timeout still leaves enough to undo everything.
            require(time.monotonic() - started < args.budget_minutes * 60, f"quá {args.budget_minutes} phút, dừng và rollback")
            item["previous"] = registered(aws, item["previous"], item["definition"])
            cd_labels(item["next"], item["service"]).update({PREVIOUS_LABEL: item["previous"], RUN_LABEL: stamp})
            arn = register(aws, item["next"])
            log(f"Deploy {item['service']} -> {arn.rsplit('/', 1)[-1]}")
            touched.append((item["service"], item["previous"]))
            update_and_wait(aws, item["service"], arn, args.timeout)
            log("  ổn định")
        smoke_test(args.api_origin)
    except OperationError:
        if touched:
            failed = rollback(aws, touched, args.timeout)
            result["rollback"] = "failed" if failed else "done"
            result["rollback_failed"] = failed
        raise
    except KeyboardInterrupt:
        # A cancelled GitHub job is killed seconds later: no time to roll back, so say what is left as it is.
        result["rollback"] = "failed"
        result["rollback_failed"] = [service for service, _ in touched]
        raise OperationError("bị huỷ giữa chừng, không kịp rollback") from None


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--rollback", action="store_true", help="undo the last run; --release and --registry are not used")
    parser.add_argument("--release", default="", help="full commit SHA; its images are <registry>/<service>:sha-<7>")
    parser.add_argument("--registry", default="", help="ghcr.io/<owner>/<repo>")
    parser.add_argument("--services", default="changed", help="changed, all, redis-config, catalog-warmup, product-capacity, gateway-load-test, gateway-protected, or a comma-separated list")
    parser.add_argument("--allow-migrations", action="store_true")
    parser.add_argument("--dry-run", action="store_true", help="print the plan, change nothing")
    parser.add_argument("--api-origin", default=API_ORIGIN)
    parser.add_argument("--timeout", type=int, default=900, help="seconds for one service to become stable")
    parser.add_argument("--budget-minutes", type=int, default=75, help="start no further service after this long")
    parser.add_argument("--result", default="results/deploy.json", help="summary for notify_discord.py")
    args = parser.parse_args(argv)
    if not args.rollback and not (re.fullmatch(r"[0-9a-f]{40}", args.release) and args.registry):
        parser.error("--release must be a full lowercase commit SHA, with --registry")
    return args


def main(argv=None, aws=None) -> int:
    args = parse_args(argv)
    result = {"name": "deploy", "status": "failure", "release": args.release, "dry_run": args.dry_run, "undo": args.rollback, "services": []}
    lock = None
    try:
        require(args.rollback or commit_known(args.release), f"commit {args.release} không có trong bản git này")
        aws = aws or Cli(None, ACCOUNT)
        aws.verify_identity()
        if not args.dry_run:
            try:
                lock = lock_acquire(aws, ARTIFACTS_BUCKET)
            except OperationError as exc:
                raise OperationError(f"không lấy được khoá s3://{ARTIFACTS_BUCKET}/operations/environment.lock "
                                     f"(có thao tác khác đang chạy?): {exc}") from exc
        (undo_last_run if args.rollback else deploy)(aws, args, result)
        result["status"] = "success"
    except OperationError as exc:
        result["error"] = str(exc)
        log(f"::error::{exc}".replace("\n", " "))
    finally:
        if lock:
            try:
                lock_release(aws, ARTIFACTS_BUCKET, *lock)
            except OperationError as exc:
                log(f"::error::Không nhả được khoá environment.lock: {exc}")
                result["status"] = "failure"
                result.setdefault("error", "không nhả được khoá environment.lock")
        path = Path(args.result)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(result, ensure_ascii=False, indent=1), encoding="utf-8")
    return 0 if result["status"] == "success" else 1


if __name__ == "__main__":
    raise SystemExit(main())
