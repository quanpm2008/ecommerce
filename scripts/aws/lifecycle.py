#!/usr/bin/env python3
"""Operator-controlled start/stop/status for the approved ECS + Kafka topology."""
from __future__ import annotations
import argparse
import json
import re
import shlex
import sys
import time
import tempfile
from pathlib import Path
from operations import Aws, OperationError, KEYS, MIGRATION_MARKER, access_mode, emit_error, load_outputs, require, lock_acquire, lock_release, require_legacy_hosts_stopped, exact_digest_map, lease_deadline, write_lease
from observability import validate_observability_outputs, write_observability_expectation
from datetime import datetime, timezone
from observability_release import collector_images

TOPICS = ("ecommerce.identity.events.v1", "ecommerce.order.events.v1", "ecommerce.payment.events.v1", "ecommerce.finance.events.v1", "seller.registered", "seller.approved", "seller.rejected", "seller.banned", "seller.unbanned", "customer.banned", "customer.unbanned", "user.disabled", "user.enabled", "product.removed")


def parser():
    p=argparse.ArgumentParser(description=__doc__ + "\nNo automatic stop is installed. start requires --hours 1..168 and writes an operator lease; operator must run stop. AWS account, region, IDs and budget are verified from Terraform outputs.")
    p.add_argument("action", choices=("status","start","stop"))
    p.add_argument("--outputs", required=True, help="terraform output -json file")
    p.add_argument("--profile", help="AWS CLI profile")
    p.add_argument("--hours", type=int, help="mandatory for start, 1..168")
    p.add_argument("--timeout", type=int, default=600, help="bounded readiness/drain timeout in seconds")
    p.add_argument("--approve-open-maintenance", action="store_true", help="explicit approval for acceptance gate and public opening")
    p.add_argument("--acceptance-proof", help="receipt with real provider payment ID, transaction ID, token and API path")
    p.add_argument("--confirm-no-inflight", action="store_true", help="mandatory for stop after the operator confirms no live test/payment is in flight")
    return p


def validate_outputs(o):
    require(o["region"] == "ap-southeast-1", "region mismatch")
    validate_observability_outputs(o)
    require(o.get("enable_applications") is True, "enable_applications must be true before starting or deploying services")
    e=o["ecs"]
    require(set(e.get("service_names",{})) == set(KEYS), "ECS service IDs must contain exactly nine services")
    require(set(e.get("task_definition_arns",{})) == set(KEYS), "task definition IDs must contain exactly nine services")
    require(set(e.get("security_group_ids",{})) == set(KEYS) and e.get("bootstrap_security_group_id"),"task security-group outputs incomplete")
    require(e.get("cluster_arn","").startswith(f"arn:aws:ecs:{o['region']}:{o['aws_account_id']}:cluster/"),"ECS cluster target mismatch")
    for key,arn in e["task_definition_arns"].items():
        require(arn.startswith(f"arn:aws:ecs:{o['region']}:{o['aws_account_id']}:task-definition/"),f"task definition target mismatch: {key}")
    require(set(o["image_repositories"]) == set(KEYS) | {"payment-simulator"},"ECR repository outputs incomplete")
    d=o["hosts"].get("d",{})
    require(bool(d.get("instance_id")) and d.get("private_ip")=="10.42.1.40", "Kafka D host ID/private IP missing or unexpected")
    mode=access_mode(o)
    domain=o.get("domain_name")
    edge=o.get("edge",{})
    if mode=="ssm":
        require(domain is None,"SSM access requires domain_name absent or null")
        require(edge.get("api_origin")=="https://localhost:8443" and edge.get("pay_origin")=="https://localhost:8444","SSM API/pay origins must be exact loopback HTTPS origins")
        require(edge.get("alb_arn") is None and edge.get("listener_arn") is None and edge.get("maintenance_rule_arn") is None,"SSM access forbids public load-balancer outputs")
        require(edge.get("ssm_target_instance_id")==d["instance_id"],"SSM target must be Kafka host D")
        require(edge.get("ssm_remote_hosts")=={"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"},"SSM remote hosts must be private gateway and payment services")
        groups=edge.get("public_ingress_security_group_ids")
        require(isinstance(groups,list) and len(groups)==3 and all(isinstance(x,str) and x for x in groups),"SSM isolation security-group outputs missing")
        require(bool(edge.get("vpc_id")),"SSM isolation VPC output missing")
    elif mode in ("cloudfront", "api_gateway"):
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
        for key in ("alb_arn","listener_arn","maintenance_rule_arn","gateway_target_group_arn","simulator_target_group_arn","alb_security_group_id"):
            require(bool(edge.get(key)),f"{mode} edge output missing: {key}")
        require(edge.get("maintenance_priority")==1,f"{mode} maintenance rule priority output must be 1")
        require(edge.get("alb_scheme")=="internal" and edge.get("listener_port")==80,f"{mode} origin must be an internal ALB HTTP:80 listener")
        require(edge.get("ssm_target_instance_id")==d["instance_id"],f"{mode} operator tunnel target must be Kafka host D")
        require(edge.get("ssm_remote_hosts")=={"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"},f"{mode} operator tunnel must target only private gateway and payment services")
    elif mode=="public":
        require(re.fullmatch(r"[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+",domain or "") is not None,"real purchased domain missing")
        require(not any(x in domain for x in ("localhost","example.com","example.net","example.org",".example",".test")),"placeholder domain is forbidden")
        for key in ("maintenance_rule_arn","listener_arn","gateway_target_group_arn","simulator_target_group_arn","api_origin","pay_origin"):
            require(bool(edge.get(key)),f"ALB output missing: {key}")
        require(edge["api_origin"]=="https://api."+domain and edge["pay_origin"]=="https://pay."+domain,"ALB origins do not exactly match purchased domain")
    require(bool(o.get("rds",{}).get("identifier")),"RDS identifier output missing")

def maintenance_rule(aws,o):
    rows=aws.json(["elbv2","describe-rules","--listener-arn",o["edge"]["listener_arn"]]).get("Rules",[])
    matches=[r for r in rows if str(r.get("Priority"))==str(o["edge"].get("maintenance_priority",1))]
    require(len(matches)<=1,"multiple rules occupy the maintenance priority")
    if not matches:
        return None
    # DescribeRules omits ListenerArn; the scoped API query establishes it.
    matches[0].setdefault("ListenerArn",o["edge"]["listener_arn"])
    return matches[0]


def verify_maintenance_rule(rule,o):
    require(rule is not None,"maintenance rule missing")
    edge=o["edge"]
    require(rule.get("ListenerArn")==edge["listener_arn"],"maintenance rule listener differs from Terraform")
    if access_mode(o) in ("cloudfront","api_gateway"):
        paths={v for c in rule.get("Conditions",[]) if c.get("Field")=="path-pattern" for v in (c.get("Values") or c.get("PathPatternConfig",{}).get("Values",[]))}
        require(paths=={"/*"} and len(rule.get("Conditions",[]))==1,"private-origin maintenance rule path condition must match /* without narrowing conditions")
    else:
        hosts={v for c in rule.get("Conditions",[]) if c.get("Field")=="host-header" for v in (c.get("Values") or c.get("HostHeaderConfig",{}).get("Values",[]))}
        require(hosts=={f"api.{o['domain_name']}",f"pay.{o['domain_name']}"},"maintenance rule host conditions do not match exact API/pay domains")
    require(any(a.get("Type")=="fixed-response" and str(a.get("FixedResponseConfig",{}).get("StatusCode"))=="503" for a in rule.get("Actions",[])),"maintenance rule must return 503")


def verify_private_isolation(aws,o):
    edge=o["edge"]
    groups=edge["public_ingress_security_group_ids"]
    found=aws.json(["ec2","describe-security-groups","--group-ids",*groups]).get("SecurityGroups",[])
    require({g.get("GroupId") for g in found}==set(groups),"SSM isolation security groups could not be verified")
    require(all(g.get("VpcId")==edge["vpc_id"] for g in found),"SSM isolation security group is outside the expected VPC")
    rules=aws.json(["ec2","describe-security-group-rules","--filters",f"Name=group-id,Values={','.join(groups)}"]).get("SecurityGroupRules",[])
    referenced_groups=set()
    for rule in rules:
        if rule.get("IsEgress"):
            continue
        require(not rule.get("CidrIpv4") and not rule.get("CidrIpv6") and not rule.get("PrefixListId"),f"SSM isolation violation: ingress CIDR or prefix-list source on {rule.get('GroupId')}; remove public ingress")
        ref=rule.get("ReferencedGroupInfo",{})
        ref_id=ref.get("GroupId")
        require(isinstance(ref_id,str) and ref_id,f"SSM isolation violation: ingress is not a private VPC security-group reference on {rule.get('GroupId')}")
        require(ref.get("VpcId") in (None,edge["vpc_id"]),f"SSM isolation violation: ingress references a security group outside the target VPC on {rule.get('GroupId')}")
        referenced_groups.add(ref_id)
    if referenced_groups:
        refs=aws.json(["ec2","describe-security-groups","--group-ids",*sorted(referenced_groups)]).get("SecurityGroups",[])
        require({g.get("GroupId") for g in refs}==referenced_groups and all(g.get("VpcId")==edge["vpc_id"] for g in refs),"SSM isolation violation: referenced ingress security group is missing or outside the target VPC")
    lbs=aws.json(["elbv2","describe-load-balancers"]).get("LoadBalancers",[])
    public=[lb.get("LoadBalancerArn") for lb in lbs if lb.get("VpcId")==edge["vpc_id"] and lb.get("Scheme")=="internet-facing"]
    require(not public,"SSM isolation violation: internet-facing load balancer exists in the target VPC")


def verify_maintenance(aws,o,expected=True):
    if access_mode(o)=="ssm":
        require(expected,"SSM private access cannot approve opening public maintenance")
        verify_private_isolation(aws,o)
        return
    rule=maintenance_rule(aws,o)
    if not expected:
        require(rule is None,"maintenance rule still exists")
        return
    verify_maintenance_rule(rule,o)
def put_gate(aws,o):
    require(access_mode(o)!="ssm","SSM private access cannot create or remove a public maintenance gate")
    rule=maintenance_rule(aws,o)
    if rule:
        verify_maintenance_rule(rule,o)
        return
    edge=o["edge"]
    if access_mode(o) in ("cloudfront","api_gateway"):
        conditions=[{"Field":"path-pattern","PathPatternConfig":{"Values":["/*"]}}]
    else:
        conditions=[{"Field":"host-header","HostHeaderConfig":{"Values":[f"api.{o['domain_name']}",f"pay.{o['domain_name']}"]}}]
    actions=[{"Type":"fixed-response","FixedResponseConfig":{"StatusCode":"503","ContentType":"text/plain","MessageBody":"maintenance"}}]
    aws.json(["elbv2","create-rule","--listener-arn",edge["listener_arn"],"--priority",str(edge.get("maintenance_priority",1)),"--conditions",json.dumps(conditions),"--actions",json.dumps(actions)])
    verify_maintenance(aws,o,True)





def prove_acceptance(aws,o,path,*,lease_end,owner):
    require(access_mode(o)!="ssm","SSM private access cannot approve opening public maintenance")
    require(path,"maintenance cannot be removed without an acceptance receipt")
    try:
        with open(path) as f: proof=json.load(f)
    except (OSError,ValueError) as exc:
        raise OperationError("acceptance proof file unavailable or invalid") from exc
    require(proof.get("provider_test_status")=="passed" and proof.get("payment_id") and proof.get("provider_transaction_id"),"acceptance receipt needs a successful real provider create/query record")
    token=proof.get("payment_token")
    require(isinstance(token,str) and re.fullmatch(r"[A-Za-z0-9._~-]{8,512}",token) is not None,"acceptance receipt needs a provider-created payment token")
    api_path=proof.get("api_path")
    require(isinstance(api_path,str) and api_path.startswith("/api/v1/") and not api_path.startswith("//"),"acceptance receipt must name a real GET API path under /api/v1/")
    for name in ("gateway_target_group_arn","simulator_target_group_arn"):
        tg=aws.json(["elbv2","describe-target-health","--target-group-arn",o["edge"][name]])
        rows=tg.get("TargetHealthDescriptions",[])
        require(bool(rows) and all(x.get("TargetHealth",{}).get("State")=="healthy" for x in rows),f"target group health check failed: {name}")
    rule=maintenance_rule(aws,o)
    verify_maintenance_rule(rule,o)
    now = datetime.now(timezone.utc)
    deadline = datetime.fromisoformat(lease_end.replace("Z", "+00:00"))
    require((deadline-now).total_seconds() >= 120, "at least 120 seconds must remain in the lease")
    write_observability_expectation(aws, o, owner=owner, state="expected_up", lease_end=lease_end, now=now)
    try:
        aws.call(["elbv2","delete-rule","--rule-arn",rule["RuleArn"]])
        verify_maintenance(aws,o,False)
        import urllib.request
        import urllib.error
        api_url=o["edge"]["api_origin"]+api_path
        deadline=time.monotonic()+60
        while True:
            try:
                with urllib.request.urlopen(api_url,timeout=10) as response:
                    require(200<=response.status<300,"real public API request was not successful")
                break
            except urllib.error.HTTPError as exc:
                maintenance_body=rule["Actions"][0]["FixedResponseConfig"].get("MessageBody")
                try:
                    is_maintenance = (exc.code==503 and exc.headers.get("Server")=="awselb/2.0"
                        and maintenance_body is not None and exc.read()==maintenance_body.encode("utf-8"))
                finally:
                    exc.close()
                if not is_maintenance or time.monotonic()>=deadline:
                    raise
                time.sleep(2)
        page_url=o["edge"]["pay_origin"]+"/pay/"+token
        with urllib.request.urlopen(page_url,timeout=10) as response:
            body=response.read().decode("utf-8","replace")
            require(response.status==200 and proof["provider_transaction_id"] in body,"provider-backed payment page did not match provider query receipt")
    except Exception as exc:
        put_gate(aws,o)
        if isinstance(exc,OperationError): raise
        raise OperationError("real API/provider acceptance failed; maintenance restored") from exc




def ssm(aws, instance, shell, timeout=900):
    command=aws.json(["ssm","send-command","--instance-ids",instance,"--document-name","AWS-RunShellScript","--parameters",json.dumps({"commands":["/bin/bash -c "+shlex.quote(shell)]}),"--timeout-seconds",str(timeout)])
    command_id=command.get("Command",{}).get("CommandId")
    require(command_id,"SSM command was not accepted")
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        result=aws.json(["ssm","get-command-invocation","--command-id",command_id,"--instance-id",instance])
        status=result.get("Status")
        if status in ("Success","Failed","Cancelled","TimedOut","Cancelling"):
            require(status=="Success","Kafka host command failed (output withheld)")
            return
        time.sleep(3)
    raise OperationError("Kafka host SSM command timed out")
def ensure_kafka_host_running(aws,o,timeout):
    instance=o["hosts"]["d"]["instance_id"]
    rows=aws.json(["ec2","describe-instances","--instance-ids",instance]).get("Reservations",[])
    states=[i.get("State",{}).get("Name") for r in rows for i in r.get("Instances",[])]
    require(states==["running"] or states==["stopped"],"Kafka D instance state is not uniquely running/stopped")
    if states[0]=="stopped":
        aws.call(["ec2","start-instances","--instance-ids",instance])
        aws.call(["ec2","wait","instance-running","--instance-ids",instance],timeout=timeout)
        aws.call(["ec2","wait","instance-status-ok","--instance-ids",instance],timeout=timeout)


def start_rds(aws,o,timeout):
    identifier=o["rds"]["identifier"]
    rows=aws.json(["rds","describe-db-instances","--db-instance-identifier",identifier]).get("DBInstances",[])
    require(len(rows)==1,"RDS instance not found")
    state=rows[0].get("DBInstanceStatus")
    if state=="stopped":
        aws.call(["rds","start-db-instance","--db-instance-identifier",identifier])
    elif state not in ("available","starting"):
        raise OperationError("RDS is not in a safe startable state")
    aws.call(["rds","wait","db-instance-available","--db-instance-identifier",identifier],timeout=timeout)


def stop_rds(aws,o,timeout):
    identifier=o["rds"]["identifier"]
    rows=aws.json(["rds","describe-db-instances","--db-instance-identifier",identifier]).get("DBInstances",[])
    require(len(rows)==1,"RDS instance not found")
    state=rows[0].get("DBInstanceStatus")
    if state=="stopped":
        return
    require(state in ("available","stopping"),"RDS is not in a safe stop state")
    if state=="available":
        aws.call(["rds","stop-db-instance","--db-instance-identifier",identifier])
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        rows=aws.json(["rds","describe-db-instances","--db-instance-identifier",identifier]).get("DBInstances",[])
        require(len(rows)==1,"RDS instance not found during shutdown")
        state=rows[0].get("DBInstanceStatus")
        if state=="stopped":
            return
        require(state in ("available","stopping"),"RDS entered an unexpected shutdown state")
        time.sleep(5)
    raise OperationError("RDS stopped state was not observed before shutdown timeout")


def stop_kafka_host(aws,o,timeout):
    instance=o["hosts"]["d"]["instance_id"]
    rows=aws.json(["ec2","describe-instances","--instance-ids",instance]).get("Reservations",[])
    states=[i.get("State",{}).get("Name") for r in rows for i in r.get("Instances",[])]
    require(states==["running"] or states==["stopped"],"Kafka D instance state is not uniquely running/stopped")
    if states[0]=="running":
        release=aws.call(["ssm","get-parameter","--name","/ecommerce/cloud-course/operations/kafka-runtime-release","--query","Parameter.Value","--output","text"])
        require(re.fullmatch(r"[0-9a-f]{40}",release) is not None,"recorded Kafka runtime release missing or invalid")
        script="sudo docker compose --env-file /run/ecommerce/kafka.env -f /opt/ecommerce/releases/"+release+"/compose.d.yaml down --timeout 60"
        ssm(aws,instance,script,timeout)
        aws.call(["ec2","stop-instances","--instance-ids",instance])
        aws.call(["ec2","wait","instance-stopped","--instance-ids",instance],timeout=timeout)


def kafka_start(aws,o):
    d=o["hosts"]["d"]
    release=o["image_release"]
    bucket=o["artifacts_bucket"]
    # Script never formats/reinitializes storage. Cluster ID is required in SSM and
    # must match meta.properties if it exists; Compose's mount guard remains active.
    script="set -euo pipefail; R=/opt/ecommerce/releases/"+release+"; sudo mkdir -p \"$R\"; for f in compose.d.yaml start-service.sh SHA256SUMS; do sudo aws --region ap-southeast-1 s3 cp \"s3://"+bucket+"/runtime/d/"+release+"/$f\" \"$R/$f\" --only-show-errors; done; cd \"$R\"; sha256sum -c SHA256SUMS; ID=$(aws --region ap-southeast-1 ssm get-parameter --name /ecommerce/cloud-course/d/kafka/cluster-id --with-decryption --query Parameter.Value --output text); test -n \"$ID\"; DATA=/srv/ecommerce/kafka; if [ -f \"$DATA/meta.properties\" ]; then grep -Fx \"cluster.id=$ID\" \"$DATA/meta.properties\"; else if [ -d \"$DATA/lost+found\" ]; then sudo rmdir -- \"$DATA/lost+found\"; fi; if [ -n \"$(find \"$DATA\" -mindepth 1 -maxdepth 1 -print -quit)\" ]; then echo 'Kafka data exists without meta.properties; refusing to format' >&2; exit 1; fi; fi; sudo mkdir -p /run/ecommerce; ENV_TMP=$(sudo mktemp /run/ecommerce/kafka.env.XXXXXX); trap 'sudo rm -f \"$ENV_TMP\"' EXIT; printf 'KAFKA_CLUSTER_ID=%s\\nHOST_D_PRIVATE_IP=%s\\nKAFKA_DATA_DIR=/srv/ecommerce/kafka\\n' \"$ID\" '"+d["private_ip"]+"' | sudo tee \"$ENV_TMP\" >/dev/null; sudo mv -f \"$ENV_TMP\" /run/ecommerce/kafka.env; trap - EXIT; sudo docker compose --env-file /run/ecommerce/kafka.env -f compose.d.yaml up -d; for i in $(seq 1 40); do sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server 127.0.0.1:9092 >/dev/null 2>&1 && break; sleep 5; done; sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server 127.0.0.1:9092 >/dev/null"
    ssm(aws,d["instance_id"],script,1200)
    aws.call(["ssm","put-parameter","--name","/ecommerce/cloud-course/operations/kafka-runtime-release","--type","String","--overwrite","--value",release])
    topic_words=" ".join(shlex.quote(x) for x in TOPICS)
    create=("set -e; for t in "+topic_words+"; do sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 --create --if-not-exists --topic \"$t\" --partitions 3 --replication-factor 1 --config min.insync.replicas=1 --config retention.ms=604800000 --config retention.bytes=134217728 --config segment.bytes=67108864; done")
    ssm(aws,d["instance_id"],create,600)
    verify=("set -e; for t in "+topic_words+"; do D=$(sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-topics.sh --bootstrap-server 127.0.0.1:9092 --describe --topic \"$t\"); echo \"$D\" | grep -q 'PartitionCount: 3'; echo \"$D\" | grep -q 'ReplicationFactor: 1'; done")
    ssm(aws,d["instance_id"],verify,600)
    configs=("set -e; for t in "+topic_words+"; do sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-configs.sh --bootstrap-server 127.0.0.1:9092 --entity-type topics --entity-name \"$t\" --alter --add-config min.insync.replicas=1,retention.ms=604800000,retention.bytes=134217728,segment.bytes=67108864; done")
    ssm(aws,d["instance_id"],configs,600)
    config_verify=("set -e; for t in "+topic_words+"; do C=$(sudo docker exec ecommerce-d-kafka-1 /opt/kafka/bin/kafka-configs.sh --bootstrap-server 127.0.0.1:9092 --entity-type topics --entity-name \"$t\" --describe); for cfg in min.insync.replicas=1 retention.ms=604800000 retention.bytes=134217728 segment.bytes=67108864; do echo \"$C\" | grep -Fq \"$cfg\"; done; done")
    ssm(aws,d["instance_id"],config_verify,600)


def get_service(aws,o,name):
    return aws.json(["ecs","describe-services","--cluster",o["ecs"]["cluster_arn"],"--services",o["ecs"]["service_names"][name]]).get("services",[])


def require_deployment_ready(aws, o):
    markers = aws.json(["s3api", "list-objects-v2", "--bucket", o["artifacts_bucket"],
                        "--prefix", MIGRATION_MARKER, "--max-keys", "1"])
    require(not markers.get("Contents"), "unfinished migration permission operation; recover deploy and verify CREATE revocation before start")
    active = aws.json(["ecs", "list-tasks", "--cluster", o["ecs"]["cluster_arn"],
                       "--started-by", "ecommerce-operator"]).get("taskArns", [])
    require(not active, "one-off operator tasks remain; stop and recover before starting services")
    with tempfile.TemporaryDirectory(prefix="deployment-proof-") as tmp:
        target = Path(tmp, "deployment.json")
        aws.call(["s3api", "get-object", "--bucket", o["artifacts_bucket"],
                  "--key", f"releases/{o['image_release']}/deployment.json", str(target)])
        try:
            proof = json.loads(target.read_text())
        except (OSError, ValueError) as exc:
            raise OperationError("successful deployment proof is missing; run deploy before start") from exc
    expected = {
        "release": o["image_release"], "account": o["aws_account_id"], "region": o["region"],
        "task_definitions": o["ecs"]["task_definition_arns"],
        "images": {name: {"repository": o["image_repositories"][name], "digest": digest}
                   for name, digest in exact_digest_map(o).items()},
    }
    collectors = collector_images(o)
    if collectors:
        expected["observability_images"] = collectors
    if access_mode(o)=="cloudfront":
        expected.update({
            "access_mode":"cloudfront",
            "public_origins":{"api":o["edge"]["api_origin"],"pay":o["edge"]["pay_origin"]},
            "cloudfront":{key:o["edge"][key] for key in ("cloudfront_distribution_id","cloudfront_domain_name","vpc_origin_id")},
        })
    elif access_mode(o)=="api_gateway":
        expected.update({
            "access_mode":"api_gateway",
            "public_origins":{"api":o["edge"]["api_origin"],"pay":o["edge"]["pay_origin"]},
            "api_gateway":{key:o["edge"][key] for key in ("api_gateway_id","api_gateway_endpoint","api_gateway_vpc_link_id","api_gateway_integration_id","api_gateway_stage_name")},
        })
    require(all(proof.get(key) == value for key, value in expected.items()),
            "successful deployment proof does not match this release; run deploy before start")


def set_autoscaling_suspended(aws, o, key, suspended):
    cluster = o["ecs"]["cluster_arn"].rsplit("/", 1)[-1]
    resource_id = f"service/{cluster}/{o['ecs']['service_names'][key]}"
    targets = aws.json(["application-autoscaling", "describe-scalable-targets", "--service-namespace", "ecs", "--scalable-dimension", "ecs:service:DesiredCount", "--resource-ids", resource_id]).get("ScalableTargets", [])
    if not targets:
        return
    state = json.dumps({"DynamicScalingInSuspended": suspended, "DynamicScalingOutSuspended": suspended, "ScheduledScalingSuspended": suspended}, separators=(",", ":"))
    aws.call(["application-autoscaling", "register-scalable-target", "--service-namespace", "ecs", "--scalable-dimension", "ecs:service:DesiredCount", "--resource-id", resource_id, "--suspended-state", state])


def start_services(aws,o,timeout):
    order=("discovery-service","identity-service","product-service","cart-service","order-service","payment-service","finance-service","notification-service","gateway-service")
    for key in order:
        rows=get_service(aws,o,key); require(len(rows)==1,f"service unavailable: {key}")
        service=rows[0]; name=o["ecs"]["service_names"][key]
        current=service.get("taskDefinition",""); terraform=o["ecs"]["task_definition_arns"][key]
        # The backend CD (deploy/ecs-deploy.py) registers newer revisions of the same family: keep the one deployed last.
        require(current.rsplit(":",1)[0]==terraform.rsplit(":",1)[0],f"{key} uses a task definition of another family")
        if current!=terraform:
            print(f"{key}: keeping {current.rsplit('/',1)[-1]} (deployed by CD), Terraform has {terraform.rsplit('/',1)[-1]}")
        if service.get("desiredCount",0)==0:
            aws.json(["ecs","update-service","--cluster",o["ecs"]["cluster_arn"],"--service",name,"--desired-count","1"])
        aws.call(["ecs","wait","services-stable","--cluster",o["ecs"]["cluster_arn"],"--services",name],timeout=timeout)
        set_autoscaling_suspended(aws, o, key, False)


def main():
    a=parser().parse_args()
    try:
        o=load_outputs(a.outputs); validate_outputs(o)
        require(not (a.approve_open_maintenance and access_mode(o)=="ssm"),"SSM private access cannot approve opening public maintenance")
        lease_end=None
        if a.action=="start":
            lease_end=lease_deadline(o,a.hours)
        else:
            require(a.hours is None,"--hours is only valid with start")
            require(not a.approve_open_maintenance and not a.acceptance_proof,"maintenance approval/proof is only valid with start")
        require(a.confirm_no_inflight == (a.action=="stop"),"--confirm-no-inflight is required only for stop")
        aws=Aws(a.profile,o["aws_account_id"],o["region"]); aws.verify_identity()
        if a.action=="status":
            for key in KEYS:
                rows=get_service(aws,o,key); require(len(rows)==1,f"service unavailable: {key}")
                r=rows[0]; print(f"{key}: desired={r.get('desiredCount')} running={r.get('runningCount')} pending={r.get('pendingCount')}")
            return 0
        owner,etag=lock_acquire(aws,o["artifacts_bucket"])
        try:
            if a.action=="start":
                verify_maintenance(aws,o,True)
                require_legacy_hosts_stopped(aws,o["hosts"])
                require_deployment_ready(aws,o)
                write_observability_expectation(aws, o, owner=owner, state="maintenance")
                write_lease(aws,owner,o,a.hours,lease_end)
                start_rds(aws,o,a.timeout)
                ensure_kafka_host_running(aws,o,a.timeout)
                kafka_start(aws,o)
                start_services(aws,o,a.timeout)
                if a.approve_open_maintenance:
                    prove_acceptance(aws,o,a.acceptance_proof,lease_end=lease_end,owner=owner)
                    print("Real API/provider/TG acceptance passed; maintenance rule removed by explicit operator approval.")
                elif access_mode(o)=="ssm":
                    print("SSM private services started; no public endpoint or public maintenance gate is enabled. This is not full end-to-end acceptance.")
                else:
                    print("Services started; maintenance remains enabled. Operator must run stop before lease end; no automatic stop exists.")
            else:
                if access_mode(o)=="ssm":
                    verify_maintenance(aws,o,True)
                else:
                    put_gate(aws,o)
                try:
                    write_observability_expectation(aws, o, owner=owner, state="stopping")
                except Exception as exc:
                    monitor_error = exc
                else:
                    monitor_error = None
                # Drain before scaling; public maintenance or private isolation is verified first.
                time.sleep(60)
                for key in ("gateway-service","notification-service","finance-service","payment-service","order-service","cart-service","product-service","identity-service","discovery-service"):
                    rows=get_service(aws,o,key); require(len(rows)==1,f"service unavailable: {key}")
                    name=o["ecs"]["service_names"][key]
                    set_autoscaling_suspended(aws, o, key, True)
                    aws.json(["ecs","update-service","--cluster",o["ecs"]["cluster_arn"],"--service",name,"--desired-count","0"])
                    aws.call(["ecs","wait","services-stable","--cluster",o["ecs"]["cluster_arn"],"--services",name],timeout=a.timeout)
                    final=get_service(aws,o,key)[0]
                    require(final.get("runningCount")==0 and final.get("pendingCount")==0,f"{key} tasks did not drain")
                stop_kafka_host(aws,o,a.timeout)
                stop_rds(aws,o,a.timeout)
                try:
                    write_observability_expectation(aws, o, owner=owner, state="maintenance", stopped=True)
                except Exception as exc:
                    monitor_error = monitor_error or exc
                if monitor_error is not None:
                    raise OperationError("resources stopped, but observability expectation update failed") from monitor_error
                if access_mode(o)=="ssm":
                    print("Stopped ECS services, Kafka host, then RDS; private isolation verified and resources retained.")
                else:
                    print("Stopped ECS services, Kafka host, then RDS; maintenance remains enabled. Storage and host were retained.")
        finally:
            lock_release(aws,o["artifacts_bucket"],owner,etag)
        return 0
    except Exception as exc: return emit_error(exc)

if __name__=="__main__": raise SystemExit(main())
