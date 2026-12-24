#!/usr/bin/env python3
"""Release-stage deployment coordinator; preserves public maintenance or SSM isolation."""
from __future__ import annotations

import argparse
import json
import re
import sys
import time
import tempfile
from pathlib import Path

from operations import Aws, OperationError, SCHEMAS, KEYS, MIGRATION_MARKER, access_mode, emit_error, exact_digest_map, load_outputs, require, lock_acquire, lock_release, require_legacy_hosts_stopped, lease_deadline, write_lease
from lifecycle import kafka_start, verify_maintenance
from observability import validate_observability_outputs, write_observability_expectation
from observability_release import collector_images, verify_collector_images

SUCCESS_BOOTSTRAP = {"database": "ecommerce", "schemas": list(SCHEMAS), "status": "ready"}
# Only Payment's existing V1 performs CREATE SCHEMA; the other schemas are
# provisioned by bootstrap and their migrations need no database-wide CREATE.
MIGRATION_ROLES = {"payment-service": "payment_app"}


def parse_args():
    p = argparse.ArgumentParser(description=__doc__ + "\nRequires terraform output -json after enable_applications=true, immutable image digests, exact SSM ARN map and public RDS CA. Runs bootstrap then sequential one-off application startup/migration/health proof and starts ten services; never applies Terraform or opens public maintenance.")
    p.add_argument("--outputs", required=True, help="terraform output -json")
    p.add_argument("--profile", help="AWS CLI profile")
    p.add_argument("--evidence-dir", required=True, help="private local directory for operation receipts")
    p.add_argument("--hours", required=True, type=int, help="operator lease duration, 1..168 hours; no automatic stop is installed")
    p.add_argument("--timeout", type=int, default=600, help="bounded task readiness/stability timeout")
    return p.parse_args()


def validate_outputs(o):
    exact_digest_map(o)
    collector_images(o)
    validate_observability_outputs(o)
    require(o.get("enable_applications") is True, "enable_applications must be true before task definitions and services are deployed")
    ecs = o["ecs"]
    require(set(ecs.get("service_names", {})) == set(KEYS), "ECS service_names must contain exactly ten service keys")
    require(set(ecs.get("task_definition_arns", {})) == set(KEYS), "ECS task_definition_arns must contain exactly ten service keys")
    require(set(ecs.get("security_group_ids", {})) == set(KEYS), "ECS task security-group map must contain exactly ten services")
    require(bool(ecs.get("bootstrap_security_group_id") and ecs.get("bootstrap_task_definition_arn") and ecs.get("subnet_ids")), "bootstrap task/network IDs missing")
    require(set(o["runtime_secret_arns"]) == (set(KEYS) - {"discovery-service", "gateway-service"}), "runtime secret ARN map must cover exactly eight credential-bearing containers")
    roles = {"identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "assistant_app", "simulator_app"}
    require(set(o["bootstrap_runtime_secret_arns"]) == roles, "bootstrap password ARN map must contain exactly nine database roles")
    for arn in o["bootstrap_runtime_secret_arns"].values():
        require(isinstance(arn,str) and arn.startswith(f"arn:aws:ssm:{o['region']}:{o['aws_account_id']}:parameter/"), "bootstrap password input must be a target-account SSM parameter ARN")
    require(set(o.get("log_groups", {})) >= set(KEYS) | {"bootstrap"}, "CloudWatch log groups missing for application/bootstrap")
    for key, values in o["runtime_secret_arns"].items():
        require(isinstance(values, dict) and all(isinstance(k, str) and isinstance(v, str) and v.startswith(f"arn:aws:ssm:{o['region']}:{o['aws_account_id']}:parameter/") for k, v in values.items()), f"invalid secret ARN map for {key}")
    require(bool(o["rds"].get("host") and o["rds"].get("master_secret_arn") and o.get("rds_ca_bundle_base64")), "RDS endpoint/master secret/public CA missing")
    require(o["rds"]["master_secret_arn"].startswith(f"arn:aws:secretsmanager:{o['region']}:{o['aws_account_id']}:secret:"), "RDS master secret ARN target mismatch")
    require(bool(o["hosts"].get("d", {}).get("instance_id")) and o["hosts"]["d"].get("private_ip")=="10.42.1.40", "Kafka host D ID/private IP missing or unexpected")
    mode = access_mode(o)
    domain=o.get("domain_name")
    edge=o.get("edge",{})
    if mode == "ssm":
        require(domain is None, "SSM access requires domain_name absent or null")
        require(edge.get("api_origin")=="https://localhost:8443" and edge.get("pay_origin")=="https://localhost:8444", "SSM API/pay origins must be exact loopback HTTPS origins")
        require(edge.get("alb_arn") is None and edge.get("listener_arn") is None and edge.get("maintenance_rule_arn") is None, "SSM access forbids public load-balancer outputs")
        require(edge.get("ssm_target_instance_id")==o["hosts"]["d"]["instance_id"], "SSM target must be Kafka host D")
        require(edge.get("ssm_remote_hosts")=={"gateway":"gateway-service.ecommerce.internal"}, "SSM remote hosts must target private gateway service")
        groups=edge.get("public_ingress_security_group_ids")
        require(isinstance(groups,list) and len(groups)==3 and all(isinstance(x,str) and x for x in groups), "SSM isolation security-group outputs missing")
        require(bool(edge.get("vpc_id")), "SSM isolation VPC output missing")
    elif mode in ("cloudfront","api_gateway"):
        require(domain is None,f"{mode} access requires domain_name absent or null")
        if mode=="cloudfront":
            name=edge.get("cloudfront_domain_name")
            require(isinstance(name,str) and re.fullmatch(r"d[a-z0-9]+\.cloudfront\.net",name) is not None,"CloudFront default HTTPS domain output missing or invalid")
            require(edge.get("api_origin")==f"https://{name}" and edge.get("pay_origin")==edge.get("api_origin"),"CloudFront API/pay origins must be the same exact HTTPS default domain")
            for key in ("cloudfront_distribution_id","vpc_origin_id"):
                require(bool(edge.get(key)),f"CloudFront edge output missing: {key}")
        else:
            endpoint=edge.get("api_gateway_endpoint")
            require(isinstance(endpoint,str) and re.fullmatch(r"https://[a-z0-9]+\.execute-api\.ap-southeast-1\.amazonaws\.com",endpoint) is not None,"API Gateway default HTTPS endpoint missing or invalid")
            require(edge.get("api_origin")==endpoint and edge.get("pay_origin")==endpoint,"API Gateway API/pay origins must equal its exact HTTPS endpoint")
            for key in ("api_gateway_id","api_gateway_vpc_link_id","api_gateway_integration_id","api_gateway_vpc_link_security_group_id"):
                require(bool(edge.get(key)),f"API Gateway edge output missing: {key}")
            require(edge.get("api_gateway_stage_name")=="$default","API Gateway stage must be $default")
            require(endpoint==f"https://{edge.get('api_gateway_id')}.execute-api.ap-southeast-1.amazonaws.com","API Gateway endpoint must match the API ID")
            require(edge.get("certificate_arn") is None,"API Gateway default endpoint must not claim a custom certificate")
            require(bool(edge.get("vpc_id")) and isinstance(edge.get("trusted_cidrs"),list) and bool(edge.get("trusted_cidrs")),"API Gateway private-origin outputs missing VPC/trusted CIDRs")
        for key in ("alb_arn","listener_arn","maintenance_rule_arn","gateway_target_group_arn","alb_security_group_id"):
            require(bool(edge.get(key)),f"{mode} edge output missing: {key}")
        require(edge.get("maintenance_priority")==1,f"{mode} maintenance rule priority output must be 1")
        require(edge.get("alb_scheme")=="internal" and edge.get("listener_port")==80,f"{mode} origin must be an internal ALB HTTP:80 listener")
        require(edge.get("ssm_target_instance_id")==o["hosts"]["d"]["instance_id"],f"{mode} operator tunnel target must be Kafka host D")
        require(edge.get("ssm_remote_hosts")=={"gateway":"gateway-service.ecommerce.internal"},f"{mode} operator tunnel must target only private gateway service")
    else:
        require(re.fullmatch(r"[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+",domain or "") is not None,"purchased domain output missing or invalid")
        require(not any(x in domain for x in ("localhost","example.com","example.net","example.org",".example",".test")),"placeholder domain is forbidden")
        require(edge.get("api_origin")=="https://api."+domain and edge.get("pay_origin")=="https://pay."+domain,"API/pay origins do not exactly match purchased domain")
        require(bool(edge.get("maintenance_rule_arn")),"maintenance rule output missing")
    require(set(o["image_repositories"]) == set(KEYS) | {"payment-simulator"}, "ECR repository outputs must contain ten application containers")
    for name, repository in {**o["image_repositories"],"bootstrap":o["bootstrap_repository"]}.items():
        require(isinstance(repository,str) and repository.startswith(f"{o['aws_account_id']}.dkr.ecr.{o['region']}.amazonaws.com/"),f"ECR repository target mismatch: {name}")
    require(o["ecs"]["cluster_arn"].startswith(f"arn:aws:ecs:{o['region']}:{o['aws_account_id']}:cluster/"),"ECS cluster ARN target mismatch")

def verify_manifest(aws, o):
    key = f"releases/{o['image_release']}/manifest.json"
    raw = aws.call(["s3", "cp", f"s3://{o['artifacts_bucket']}/{key}", "-", "--only-show-errors"])
    try:
        manifest = json.loads(raw)
    except ValueError as exc:
        raise OperationError("release manifest is invalid JSON") from exc
    require(manifest.get("release") == o["image_release"] and manifest.get("account") == o["aws_account_id"] and manifest.get("region") == o["region"], "release manifest target/release mismatch")
    digests = exact_digest_map(o)
    for name, digest in digests.items():
        item = manifest.get("images", {}).get(name)
        require(isinstance(item, dict) and item.get("digest") == digest, f"release manifest digest mismatch for {name}")
        require(item.get("repository") == o["image_repositories"].get(name), f"release manifest repository mismatch for {name}")
    boot = manifest.get("bootstrap", {})
    require(boot.get("repository") == o["bootstrap_repository"] and boot.get("digest") == o["bootstrap_image_digest"], "bootstrap image digest/repository mismatch")
    verify_collector_images(manifest, o)
    return manifest


def network_config(o, service_key=None):
    e = o["ecs"]
    sg = e["bootstrap_security_group_id"] if service_key is None else e["security_group_ids"].get(service_key)
    require(bool(sg) and bool(e.get("subnet_ids")), "task subnet/security-group IDs missing")
    return json.dumps({"awsvpcConfiguration": {"subnets": e["subnet_ids"], "securityGroups": [sg], "assignPublicIp": "ENABLED"}})


def start_task(aws, o, task_definition, container, environment=None, service_key=None):
    overrides = {"containerOverrides": [{"name": container, "environment": [{"name": k, "value": v} for k, v in (environment or {}).items()]}]}
    result = aws.json(["ecs", "run-task", "--cluster", o["ecs"]["cluster_arn"], "--task-definition", task_definition, "--launch-type", "FARGATE", "--platform-version", "1.4.0", "--network-configuration", network_config(o, service_key), "--overrides", json.dumps(overrides, separators=(",", ":")), "--started-by", "ecommerce-operator"])
    tasks = result.get("tasks", [])
    require(not result.get("failures") and len(tasks) == 1, "one-off ECS task could not be started")
    return tasks[0]["taskArn"]


def wait_task_stopped(aws, o, arn, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        rows = aws.json(["ecs", "describe-tasks", "--cluster", o["ecs"]["cluster_arn"], "--tasks", arn]).get("tasks", [])
        require(len(rows) == 1, "one-off task disappeared")
        task = rows[0]
        if task.get("lastStatus") == "STOPPED":
            return task
        time.sleep(2)
    raise OperationError("one-off task timed out")


def run_bootstrap(aws, o, evdir, timeout, action="bootstrap", role=None):
    params = o["bootstrap_runtime_secret_arns"]
    env = {
        "DB_PASSWORD_PARAMETER_ARNS": json.dumps(params, separators=(",", ":")),
        "MASTER_SECRET_ARN": o["rds"]["master_secret_arn"],
        "RDS_HOST": o["rds"]["host"],
        "RDS_CA_BUNDLE_BASE64": o["rds_ca_bundle_base64"],
        "AWS_REGION": o["region"],
        "BOOTSTRAP_ACTION": action,
        "MIGRATION_ROLE": role or "",
    }
    expected = SUCCESS_BOOTSTRAP if action == "bootstrap" else {
        "database": "ecommerce", "migration_role": role, "create": action == "grant", "status": "ready"}
    arn = start_task(aws, o, o["ecs"]["bootstrap_task_definition_arn"], "bootstrap", env)
    try:
        stopped = wait_task_stopped(aws, o, arn, timeout)
    except Exception:
        tasks = aws.json(["ecs", "describe-tasks", "--cluster", o["ecs"]["cluster_arn"], "--tasks", arn]).get("tasks", [])
        if tasks and tasks[0].get("lastStatus") != "STOPPED":
            aws.call(["ecs", "stop-task", "--cluster", o["ecs"]["cluster_arn"], "--task", arn, "--reason", "bootstrap exceeded bounded runtime"])
            wait_task_stopped(aws, o, arn, 120)
        raise
    container = next((c for c in stopped.get("containers", []) if c.get("name") == "bootstrap"), {})
    require(container.get("exitCode") == 0, "database bootstrap task failed (details withheld)")
    group = o.get("log_groups", {}).get("bootstrap")
    require(bool(group), "bootstrap log group output missing")
    task_id = arn.rsplit("/", 1)[-1]
    require(re.fullmatch(r"[0-9a-f]{32}", task_id) is not None, "bootstrap task ARN has no valid task ID")
    stream = f"ecs/bootstrap/{task_id}"
    deadline = time.monotonic() + min(timeout, 60)
    valid = False
    while time.monotonic() < deadline:
        streams = aws.json(["logs", "describe-log-streams", "--log-group-name", group,
                            "--log-stream-name-prefix", stream]).get("logStreams", [])
        if any(item.get("logStreamName") == stream for item in streams):
            lines = aws.json(["logs", "get-log-events", "--log-group-name", group,
                              "--log-stream-name", stream, "--start-from-head"]).get("events", [])
            for event in lines:
                try:
                    if json.loads(event.get("message", "")) == expected:
                        valid = True
                        break
                except (ValueError, TypeError):
                    pass
        if valid:
            break
        time.sleep(2)
    require(valid, "bootstrap did not emit exact database/permission proof")
    receipt = "database-bootstrap.json" if action == "bootstrap" else f"migration-{role}-{action}.json"
    Path(evdir, receipt).write_text(json.dumps({"task_arn": arn, **expected}, sort_keys=True) + "\n")


def run_migration_startup(aws, o, evdir, key, timeout):
    role = MIGRATION_ROLES.get(key)
    verify_services_stopped(aws, o)
    with tempfile.NamedTemporaryFile(mode="w", prefix="migration-marker-") as marker:
        json.dump({"release": o["image_release"], "role": role}, marker)
        marker.flush()
        aws.call(["s3api", "put-object", "--bucket", o["artifacts_bucket"],
                  "--key", MIGRATION_MARKER, "--body", marker.name])
    arn = None
    healthy = False
    try:
        if role is not None:
            run_bootstrap(aws, o, evdir, timeout, "grant", role)
        # One-off writers run while discovery and all peer services are stopped.
        environment = {"PRODUCT_WARMUP_ENABLED": "false"} if key == "product-service" else None
        arn = start_task(aws, o, o["ecs"]["task_definition_arns"][key], key, environment, service_key=key)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            rows = aws.json(["ecs", "describe-tasks", "--cluster", o["ecs"]["cluster_arn"], "--tasks", arn]).get("tasks", [])
            require(len(rows) == 1, f"{key} one-off task disappeared")
            task = rows[0]
            required_containers = {key}
            health = {c.get("name"): c.get("healthStatus") for c in task.get("containers", [])
                      if c.get("name") in required_containers}
            if task.get("lastStatus") == "RUNNING" and health.keys() == required_containers and all(s == "HEALTHY" for s in health.values()):
                healthy = True
                break
            if task.get("lastStatus") == "STOPPED":
                raise OperationError(f"{key} startup/migration task stopped before healthy")
            time.sleep(2)
        require(healthy, f"{key} did not reach healthy state before timeout")
    finally:
        try:
            if arn is not None:
                rows = aws.json(["ecs", "describe-tasks", "--cluster", o["ecs"]["cluster_arn"], "--tasks", arn]).get("tasks", [])
                require(len(rows) == 1, "migration task stop state is unknown")
                if rows[0].get("lastStatus") != "STOPPED":
                    aws.call(["ecs", "stop-task", "--cluster", o["ecs"]["cluster_arn"], "--task", arn,
                              "--reason", "completed sequential migration and startup proof"])
                wait_task_stopped(aws, o, arn, 120)
        finally:
            # Revoke even if task creation, startup, health or stop failed.
            # The persistent marker blocks lifecycle start until full recovery.
            if role is not None:
                run_bootstrap(aws, o, evdir, timeout, "revoke", role)
    Path(evdir, f"migration-{key}.json").write_text(json.dumps(
        {"service": key, "task_arn": arn, "status": "ready", "create_revoked": True}, sort_keys=True) + "\n")


def deploy_services(aws, o, timeout):
    for key, name in o["ecs"]["service_names"].items():
        rows = aws.json(["ecs", "describe-services", "--cluster", o["ecs"]["cluster_arn"], "--services", name]).get("services", [])
        require(len(rows) == 1 and rows[0].get("desiredCount") == 0, f"{key} must be desiredCount=0 before first start")
    order = ("discovery-service", "identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service", "assistant-service", "gateway-service")
    for key in order:
        name, taskdef = o["ecs"]["service_names"][key], o["ecs"]["task_definition_arns"][key]
        aws.json(["ecs", "update-service", "--cluster", o["ecs"]["cluster_arn"], "--service", name, "--task-definition", taskdef, "--desired-count", "2" if key == "product-service" else "1"])
        aws.call(["ecs", "wait", "services-stable", "--cluster", o["ecs"]["cluster_arn"], "--services", name], timeout=timeout)
    if access_mode(o)=="ssm":
        print("Ten ECS services are stable behind private SSM access; no public endpoint or public maintenance gate is enabled. This is not full end-to-end acceptance.")
    elif access_mode(o)=="cloudfront":
        print(f"Ten ECS services are stable behind CloudFront at {o['edge']['cloudfront_domain_name']}. Maintenance remains enabled until real provider/API acceptance and explicit operator approval.")
    else:
        print("Ten ECS services are stable. Maintenance remains enabled; explicit real acceptance and operator approval are required to remove it.")
def publish_deployment_manifest(aws,o):
    manifest={
        "release":o["image_release"],"account":o["aws_account_id"],"region":o["region"],
        "images":{name:{"repository":o["image_repositories"][name],"digest":digest} for name,digest in exact_digest_map(o).items()},
        "bootstrap":{"repository":o["bootstrap_repository"],"digest":o["bootstrap_image_digest"]},
        "task_definitions":o["ecs"]["task_definition_arns"],
        "bootstrap_task_definition":o["ecs"]["bootstrap_task_definition_arn"],
        "access_mode":access_mode(o),
        "public_origins":{"api":o["edge"]["api_origin"],"pay":o["edge"]["pay_origin"]},
    }
    collectors = collector_images(o)
    if collectors:
        manifest["observability_images"] = collectors
    if access_mode(o)=="cloudfront":
        manifest["cloudfront"]={key:o["edge"][key] for key in ("cloudfront_distribution_id","cloudfront_domain_name","vpc_origin_id")}
    elif access_mode(o)=="api_gateway":
        manifest["api_gateway"]={key:o["edge"][key] for key in ("api_gateway_id","api_gateway_endpoint","api_gateway_vpc_link_id","api_gateway_integration_id","api_gateway_stage_name")}
    content=(json.dumps(manifest,sort_keys=True,separators=(",",":"))+"\n").encode()
    key=f"releases/{o['image_release']}/deployment.json"
    with tempfile.TemporaryDirectory(prefix="ecommerce-deployment-") as tmp:
        source=Path(tmp,"deployment.json")
        source.write_bytes(content)
        try:
            result=aws.json(["s3api","put-object","--bucket",o["artifacts_bucket"],"--key",key,"--body",str(source),"--if-none-match","*"])
            require(bool(result.get("ETag")),"deployment manifest put omitted ETag")
        except OperationError:
            existing=Path(tmp,"existing.json")
            aws.call(["s3api","get-object","--bucket",o["artifacts_bucket"],"--key",key,str(existing)])
            require(existing.read_bytes()==content,"immutable deployment manifest already exists with different deployment data")
        current_key = "releases/current.json"
        current_matches = False
        current = aws.json(["s3api", "list-objects-v2", "--bucket", o["artifacts_bucket"],
                            "--prefix", current_key, "--max-keys", "1"])
        if any(item.get("Key") == current_key for item in current.get("Contents", [])):
            prior_file = Path(tmp, "current.json")
            aws.call(["s3api", "get-object", "--bucket", o["artifacts_bucket"],
                      "--key", current_key, str(prior_file)])
            prior = json.loads(prior_file.read_bytes())
            require(prior.get("account") == o["aws_account_id"] and prior.get("region") == o["region"]
                    and re.fullmatch(r"[0-9a-f]{40}", prior.get("release", "")),
                    "current deployment pointer has an invalid target or release")
            if prior.get("release") == o["image_release"]:
                require(prior_file.read_bytes() == content, "current release pointer differs from its immutable deployment")
                current_matches = True
            else:
                aws.call(["s3api", "copy-object", "--bucket", o["artifacts_bucket"],
                          "--copy-source", f"{o['artifacts_bucket']}/{current_key}", "--key", "releases/previous.json"])
        if not current_matches:
            aws.json(["s3api", "put-object", "--bucket", o["artifacts_bucket"],
                      "--key", current_key, "--body", str(source)])
    print(f"Immutable deployment manifest published: s3://{o['artifacts_bucket']}/{key}")




def verify_services_stopped(aws,o):
    for key,name in o["ecs"]["service_names"].items():
        rows=aws.json(["ecs","describe-services","--cluster",o["ecs"]["cluster_arn"],"--services",name]).get("services",[])
        require(len(rows)==1,f"ECS service missing: {key}")
        service=rows[0]
        require(service.get("desiredCount")==0 and service.get("runningCount")==0 and service.get("pendingCount")==0,f"{key} must be fully stopped before one-off database writers")
    active=aws.json(["ecs","list-tasks","--cluster",o["ecs"]["cluster_arn"],"--desired-status","RUNNING","--launch-type","FARGATE"]).get("taskArns",[])
    require(not active,"unexpected Fargate tasks already running in ECS cluster")


def main():
    a=parse_args()
    try:
        o=load_outputs(a.outputs); validate_outputs(o)
        lease_end=lease_deadline(o,a.hours)
        require(a.timeout>0,"timeout must be positive")
        evidence=Path(a.evidence_dir)
        evidence.mkdir(mode=0o700,parents=True,exist_ok=True)
        require(evidence.is_dir() and evidence.stat().st_mode & 0o077 == 0,"evidence directory must be private (mode 0700)")
        aws=Aws(a.profile,o["aws_account_id"],o["region"]); aws.verify_identity()
        owner,etag=lock_acquire(aws,o["artifacts_bucket"])
        try:
            verify_maintenance(aws,o,True)
            verify_manifest(aws,o)
            verify_services_stopped(aws,o)
            write_observability_expectation(aws, o, owner=owner, state="maintenance", stopped=True)
            require_legacy_hosts_stopped(aws,o["hosts"])
            rds=aws.json(["rds","describe-db-instances","--db-instance-identifier",o["rds"]["identifier"]]).get("DBInstances",[])
            require(len(rds)==1 and rds[0].get("DBInstanceStatus")=="available","RDS must be available before database bootstrap")
            write_lease(aws,owner,o,a.hours,lease_end)
            run_bootstrap(aws,o,str(evidence),a.timeout)
            kafka_start(aws,o)
            for key in ("identity-service","product-service","cart-service","order-service","payment-service","finance-service","notification-service","assistant-service"):
                run_migration_startup(aws,o,str(evidence),key,a.timeout)
            deploy_services(aws,o,a.timeout)
            publish_deployment_manifest(aws,o)
            aws.call(["s3api","delete-object","--bucket",o["artifacts_bucket"],"--key",MIGRATION_MARKER])
            print(f"Operator lease ends at {lease_end}; no automatic stop exists. Run lifecycle.py stop before then.")
            return 0
        finally:
            lock_release(aws,o["artifacts_bucket"],owner,etag)
    except Exception as exc:
        return emit_error(exc)


if __name__ == "__main__":
    raise SystemExit(main())
