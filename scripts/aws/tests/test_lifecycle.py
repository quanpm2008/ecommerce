import contextlib
import io
import json
import shlex
import subprocess
import sys
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import lifecycle
import operations


class GateAws:
    def __init__(self, rule=None): self.rule = rule; self.calls = []
    def json(self, args, **kwargs):
        self.calls.append(args)
        if args[:2] == ["ssm", "get-parameter"]:
            return {"Parameter": {"Value": json.dumps({"version": 1, "state": "maintenance", "owner": "00000000-0000-0000-0000-000000000001", "release": "a"*40, "account": "123456789012", "region": "ap-southeast-1", "api_origin": "https://api.shop.example.net", "active_from": None, "ends_at": None})}}
        if args[0:2] == ["elbv2", "describe-rules"]:
            return {"Rules": [self.rule] if self.rule else []}
        if args[0:2] == ["elbv2", "describe-target-health"]:
            return {"TargetHealthDescriptions": [{"TargetHealth": {"State": "healthy"}}]}
        if args[0:2] == ["elbv2", "create-rule"]:
            conditions = json.loads(args[args.index("--conditions") + 1])
            actions = json.loads(args[args.index("--actions") + 1])
            self.rule = {"RuleArn": "arn:new", "ListenerArn": args[args.index("--listener-arn") + 1], "Priority": args[args.index("--priority") + 1], "Conditions": conditions, "Actions": actions}
            return {"Rules": [self.rule]}
        raise AssertionError(args)
    def call(self, args, **kwargs):
        self.calls.append(args)
        if args[:2] == ["elbv2", "delete-rule"]: self.rule = None
        return "{}"


def outputs():
    return {"aws_account_id": "123456789012", "image_release": "a" * 40, "region": "ap-southeast-1", "domain_name": "shop.example.net",
            "edge": {"listener_arn": "arn:listener", "maintenance_rule_arn": "arn:terraform-rule", "maintenance_priority": 1,
                     "gateway_target_group_arn": "arn:gateway-tg",
                     "api_origin": "https://api.shop.example.net", "pay_origin": "https://pay.shop.example.net"},
            "observability": {"enabled": False, "probe_enabled": True, "expectation_parameter_name": "/ops/expectation", "probe_function_name": "probe", "alarm_names": []}}


def rule(o, hosts=None, status="503"):
    return {"RuleArn": o["edge"]["maintenance_rule_arn"], "ListenerArn": o["edge"]["listener_arn"], "Priority": "1",
            "Conditions": [{"Field": "host-header", "Values": hosts or ["api.shop.example.net", "pay.shop.example.net"]}],
            "Actions": [{"Type": "fixed-response", "FixedResponseConfig": {"StatusCode": status}}]}


class LifecycleTests(unittest.TestCase):
    def test_rds_stop_observes_real_state_and_handles_already_stopped_or_timeout(self):
        class RdsAws:
            def __init__(self, states):
                self.states = iter(states)
                self.calls = []
            def json(self, args):
                self.calls.append(args)
                return {"DBInstances": [{"DBInstanceStatus": next(self.states)}]}
            def call(self, args):
                self.calls.append(args)
        o = {"rds": {"identifier": "trial-db"}}
        aws = RdsAws(["available", "stopping", "stopped"])
        with patch.object(lifecycle.time, "sleep", return_value=None):
            lifecycle.stop_rds(aws, o, 10)
        self.assertEqual(sum(row[:2] == ["rds", "stop-db-instance"] for row in aws.calls), 1)
        stopped = RdsAws(["stopped"])
        lifecycle.stop_rds(stopped, o, 10)
        self.assertFalse(any(row[:2] == ["rds", "stop-db-instance"] for row in stopped.calls))
        waiting = RdsAws(["stopping", "stopping"])
        with patch.object(lifecycle.time, "sleep", return_value=None), patch.object(lifecycle.time, "monotonic", side_effect=[0, 1, 3]):
            with self.assertRaisesRegex(operations.OperationError, "not observed"):
                lifecycle.stop_rds(waiting, o, 2)

    def test_maintenance_requires_exact_listener_priority_hosts_and_503(self):
        o = outputs()
        lifecycle.verify_maintenance(GateAws(rule(o)), o, True)
        with self.assertRaisesRegex(operations.OperationError, "host conditions"):
            lifecycle.verify_maintenance(GateAws(rule(o, ["api.shop.example.net"])), o, True)
        with self.assertRaisesRegex(operations.OperationError, "503"):
            lifecycle.verify_maintenance(GateAws(rule(o, status="200")), o, True)

    def test_stop_gate_recreation_is_exact_and_idempotent(self):
        o = outputs()
        aws = GateAws()
        lifecycle.put_gate(aws, o)
        self.assertEqual(aws.rule["Conditions"][0]["HostHeaderConfig"]["Values"], ["api.shop.example.net", "pay.shop.example.net"])
        self.assertEqual(aws.rule["Actions"][0]["FixedResponseConfig"]["StatusCode"], "503")
        calls = len(aws.calls)
        lifecycle.put_gate(aws, o)
        self.assertEqual(len(aws.calls), calls + 1)
        self.assertEqual(aws.calls[-1][0:2], ["elbv2", "describe-rules"])

    def test_cloudfront_maintenance_is_path_wide_and_rejects_arbitrary_host_conditions(self):
        o=outputs()
        o.update({"access_mode":"cloudfront","domain_name":None})
        o["edge"].update({"cloudfront_domain_name":"d123abc.cloudfront.net","api_origin":"https://d123abc.cloudfront.net","pay_origin":"https://d123abc.cloudfront.net"})
        aws=GateAws()
        lifecycle.put_gate(aws,o)
        self.assertEqual(aws.rule["Conditions"],[{"Field":"path-pattern","PathPatternConfig":{"Values":["/*"]}}])
        aws.rule.pop("ListenerArn")  # Actual DescribeRules response omits the query's listener.
        lifecycle.verify_maintenance(GateAws(aws.rule),o,True)
        bad={**aws.rule,"Conditions":[{"Field":"host-header","Values":["attacker.example"]}]}
        with self.assertRaisesRegex(operations.OperationError,"path condition"):
            lifecycle.verify_maintenance(GateAws(bad),o,True)
        narrowed={**aws.rule,"Conditions":[*aws.rule["Conditions"],{"Field":"host-header","Values":["attacker.example"]}]}
        with self.assertRaisesRegex(operations.OperationError,"path condition"):
            lifecycle.verify_maintenance(GateAws(narrowed),o,True)
        with self.assertRaisesRegex(operations.OperationError,"acceptance receipt"):
            lifecycle.prove_acceptance(GateAws(aws.rule),o,None,lease_end="2099-01-01T00:00:00+00:00",owner="00000000-0000-0000-0000-000000000001")


    def test_kafka_topic_inventory_is_exact_and_includes_notification_literals(self):
        self.assertEqual(lifecycle.TOPICS[:4], ("ecommerce.identity.events.v1", "ecommerce.order.events.v1", "ecommerce.payment.events.v1", "ecommerce.finance.events.v1"))
        for topic in ("seller.unbanned", "customer.unbanned", "product.removed"):
            self.assertIn(topic, lifecycle.TOPICS)
        for topic in ("checkout.paid", "checkout.closed", "order.delivered", "order.cancelled", "order.confirmed",
                      "refund.succeeded", "refund.failed"):
            self.assertNotIn(topic, lifecycle.TOPICS)
        self.assertEqual(len(lifecycle.TOPICS), len(set(lifecycle.TOPICS)))

    def test_kafka_start_publishes_checksummed_runtime_and_idempotent_topic_commands(self):
        o = outputs()
        o.update({"hosts": {"d": {"instance_id": "i-0123456789abcdef0", "private_ip": "10.42.1.40"}}, "artifacts_bucket": "private-artifacts", "image_release": "c" * 40})
        class Aws:
            def __init__(self): self.ssm_calls = []; self.calls = []
            def json(self, args, **kwargs):
                if args[0:2] == ["ssm", "send-command"]:
                    self.ssm_calls.append(json.loads(args[args.index("--parameters") + 1])["commands"][0])
                    return {"Command": {"CommandId": str(len(self.ssm_calls))}}
                if args[0:2] == ["ssm", "get-command-invocation"]:
                    return {"Status": "Success"}
                raise AssertionError(args)
            def call(self, args, **kwargs):
                self.calls.append(args)
                return "{}"
        aws = Aws()
        with patch.object(lifecycle.time, "sleep", return_value=None):
            lifecycle.kafka_start(aws, o)
        self.assertEqual(len(aws.ssm_calls), 5)
        start = aws.ssm_calls[0]
        self.assertIn("sha256sum -c SHA256SUMS", start)
        self.assertIn("meta.properties", start)
        self.assertIn("refusing to format", start)
        self.assertIn("--env-file /run/ecommerce/kafka.env", start)
        create = aws.ssm_calls[1]
        self.assertIn("--if-not-exists", create)
        self.assertIn("--partitions 3", create)
        self.assertIn("--replication-factor 1", create)
        self.assertIn("ecommerce.identity.events.v1", create)
        self.assertIn("product.removed", create)
        self.assertIn("--add-config min.insync.replicas=1,retention.ms=604800000,retention.bytes=134217728,segment.bytes=67108864", aws.ssm_calls[3])
        self.assertIn("retention.ms=604800000", aws.ssm_calls[4])
        self.assertEqual(aws.calls, [["ssm", "put-parameter", "--name", "/ecommerce/cloud-course/operations/kafka-runtime-release", "--type", "String", "--overwrite", "--value", "c" * 40]])

    def test_ssm_transport_runs_bash_with_quoted_payload_and_preserves_pipe_failure(self):
        class ShellAws:
            def json(self, args, **kwargs):
                if args[:2] == ["ssm", "send-command"]:
                    command = json.loads(args[args.index("--parameters") + 1])["commands"][0]
                    self.result = subprocess.run(["/bin/sh", "-c", command], capture_output=True, text=True)
                    return {"Command": {"CommandId": "local-shell-proof"}}
                return {"Status": "Success" if self.result.returncode == 0 else "Failed"}
        with tempfile.TemporaryDirectory() as directory:
            receipt = Path(directory) / "provider's receipt.txt"
            payload = "quoted ' payload\n"
            aws = ShellAws()
            lifecycle.ssm(aws, "i-local", "set -euo pipefail; values=(ready); printf '%s' " + shlex.quote(payload) + " > " + shlex.quote(str(receipt)))
            self.assertEqual(receipt.read_text(), payload)
            marker = Path(directory) / "forbidden"
            with self.assertRaisesRegex(operations.OperationError, "host command failed"):
                lifecycle.ssm(aws, "i-local", "set -euo pipefail; false | cat; printf forbidden > " + shlex.quote(str(marker)))
            self.assertFalse(marker.exists())

    def test_kafka_stop_uses_recorded_release_and_graceful_compose_down_before_instance_stop(self):
        class Aws:
            def __init__(self): self.ssm_commands=[]; self.calls=[]
            def json(self,args,**kwargs):
                if args[0:2]==["ec2","describe-instances"]:
                    return {"Reservations":[{"Instances":[{"State":{"Name":"running"}}]}]}
                if args[0:2]==["ssm","send-command"]:
                    self.ssm_commands.append(json.loads(args[args.index("--parameters")+1])["commands"][0])
                    return {"Command":{"CommandId":"c1"}}
                if args[0:2]==["ssm","get-command-invocation"]:
                    return {"Status":"Success"}
                raise AssertionError(args)
            def call(self,args,**kwargs):
                self.calls.append(args)
                if args[0:2]==["ssm","get-parameter"]: return "c"*40
                return "{}"
        o=outputs()
        o["hosts"]={"d":{"instance_id":"i-0123456789abcdef0"}}
        aws=Aws()
        lifecycle.stop_kafka_host(aws,o,10)
        self.assertIn("--env-file /run/ecommerce/kafka.env",aws.ssm_commands[0])
        self.assertIn("/opt/ecommerce/releases/"+"c"*40+"/compose.d.yaml",aws.ssm_commands[0])
        self.assertEqual(aws.calls[1][0:2],["ec2","stop-instances"])
        self.assertEqual(aws.calls[2][0:2],["ec2","wait"])

    def test_acceptance_receipt_must_be_present_before_any_public_change(self):
        o = outputs()
        aws = GateAws(rule(o))
        with self.assertRaisesRegex(operations.OperationError, "acceptance receipt"):
            lifecycle.prove_acceptance(aws, o, None, lease_end="2099-01-01T00:00:00+00:00", owner="00000000-0000-0000-0000-000000000001")
        self.assertEqual(aws.calls, [])

    def test_failed_gate_open_control_plane_steps_restore_maintenance(self):
        class FailingGateAws(GateAws):
            def __init__(self, initial, failure):
                super().__init__(initial)
                self.failure = failure
                self.fail_read = False
            def json(self, args, **kwargs):
                if args[:2] == ["elbv2", "describe-target-health"]:
                    return {"TargetHealthDescriptions": [{"TargetHealth": {"State": "healthy"}}]}
                if args[:2] == ["elbv2", "describe-rules"] and self.fail_read:
                    self.fail_read = False
                    raise operations.OperationError("read after deletion failed")
                return super().json(args, **kwargs)
            def call(self, args, **kwargs):
                if args[:2] == ["elbv2", "delete-rule"]:
                    self.calls.append(args)
                    self.rule = None
                    if self.failure == "delete_response":
                        raise operations.OperationError("delete response lost")
                    self.fail_read = True
                    return "{}"
                return super().call(args, **kwargs)
        for mode in ("public", "api_gateway"):
            for failure in ("delete_response", "read_after_delete"):
                with self.subTest(mode=mode, failure=failure), tempfile.TemporaryDirectory() as directory:
                    o = outputs()
                    o["access_mode"] = mode
                    initial = rule(o)
                    if mode == "api_gateway":
                        initial["Conditions"] = [{"Field": "path-pattern", "PathPatternConfig": {"Values": ["/*"]}}]
                    aws = FailingGateAws(initial, failure)
                    receipt = Path(directory, "acceptance.json")
                    receipt.write_text(json.dumps({"provider_test_status": "passed", "payment_id": "fixture-id",
                        "provider_transaction_id": "provider-fixture", "provider": "VNPAY", "environment": "SANDBOX",
                        "api_path": "/api/v1/products"}))
                    with self.assertRaises(operations.OperationError):
                        lifecycle.prove_acceptance(aws, o, str(receipt), lease_end="2099-01-01T00:00:00+00:00", owner="00000000-0000-0000-0000-000000000001")
                    self.assertIsNotNone(aws.rule)
                    lifecycle.verify_maintenance_rule(aws.rule, o)
                    self.assertEqual(aws.rule["Actions"][0]["FixedResponseConfig"]["StatusCode"], "503")

    def test_gate_open_waits_only_for_its_exact_alb_maintenance_response(self):
        for mode in ("public", "api_gateway"):
            for scenario in ("propagating", "backend_body", "backend_server", "expired", "ipn_accepted"):
                with self.subTest(mode=mode, scenario=scenario), tempfile.TemporaryDirectory() as directory:
                    o = outputs()
                    o["access_mode"] = mode
                    initial = rule(o)
                    if mode == "api_gateway":
                        initial["Conditions"] = [{"Field": "path-pattern", "PathPatternConfig": {"Values": ["/*"]}}]
                    initial["Actions"][0]["FixedResponseConfig"]["MessageBody"] = "maintenance"
                    aws = GateAws(initial)
                    receipt = Path(directory, "acceptance.json")
                    receipt.write_text(json.dumps({"provider_test_status": "passed", "payment_id": "fixture-id",
                        "provider_transaction_id": "provider-fixture", "provider": "VNPAY", "environment": "SANDBOX",
                        "api_path": "/api/v1/products"}))
                    error = urllib.error.HTTPError(o["edge"]["api_origin"], 503, "Service Unavailable",
                        {"Server": "backend" if scenario == "backend_server" else "awselb/2.0"},
                        io.BytesIO(b"backend unavailable" if scenario == "backend_body" else b"maintenance"))
                    api = io.BytesIO(b"{}")
                    api.status = 200
                    ipn = io.BytesIO(b'{"RspCode":"00"}' if scenario == "ipn_accepted" else b'{"RspCode":"97"}')
                    ipn.status = 200
                    ticks = [100, 161 if scenario == "expired" else 101]
                    responses = [api, ipn] if scenario == "ipn_accepted" else [error, api, ipn]
                    with patch("urllib.request.urlopen", side_effect=responses), \
                         patch.object(lifecycle.time, "monotonic", side_effect=ticks), \
                         patch.object(lifecycle.time, "sleep") as sleep:
                        if scenario == "propagating":
                            lifecycle.prove_acceptance(aws, o, str(receipt), lease_end="2099-01-01T00:00:00+00:00", owner="00000000-0000-0000-0000-000000000001")
                            self.assertIsNone(aws.rule)
                        else:
                            with self.assertRaises(operations.OperationError):
                                lifecycle.prove_acceptance(aws, o, str(receipt), lease_end="2099-01-01T00:00:00+00:00", owner="00000000-0000-0000-0000-000000000001")
                            lifecycle.verify_maintenance_rule(aws.rule, o)
                            self.assertEqual(aws.rule["Actions"][0]["FixedResponseConfig"]["StatusCode"], "503")
                            sleep.assert_not_called()

    def test_ssm_maintenance_verifies_isolation_and_rejects_public_ingress(self):
        o=outputs()
        o["access_mode"]="ssm"
        o.pop("domain_name")
        o["hosts"]={"d":{"instance_id":"i-target"}}
        o["edge"]={"api_origin":"https://localhost:8443","pay_origin":"https://localhost:8444",
                   "alb_arn":None,"listener_arn":None,"maintenance_rule_arn":None,
                   "ssm_target_instance_id":"i-target",
                   "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal"},
                   "public_ingress_security_group_ids":["sg-a","sg-b","sg-c"],"vpc_id":"vpc-1"}
        class IsolationAws:
            def __init__(self,rules=(),lbs=(),extra_groups=()): self.rules=rules; self.lbs=lbs; self.extra_groups=extra_groups
            def json(self,args,**kwargs):
                if args[:2]==["ec2","describe-security-groups"]:
                    ids=args[args.index("--group-ids")+1:]
                    allowed=set(o["edge"]["public_ingress_security_group_ids"])|set(self.extra_groups)
                    return {"SecurityGroups":[{"GroupId":g,"VpcId":"vpc-2" if g=="sg-cross" else "vpc-1"} for g in ids if g in allowed]}
                if args[:2]==["ec2","describe-security-group-rules"]: return {"SecurityGroupRules":self.rules}
                if args[:2]==["elbv2","describe-load-balancers"]: return {"LoadBalancers":self.lbs}
                raise AssertionError(args)
        private_rule={"GroupId":"sg-a","IsEgress":False,"ReferencedGroupInfo":{"GroupId":"sg-source"}}
        lifecycle.verify_maintenance(IsolationAws([private_rule],extra_groups=("sg-source",)),o,True)
        with self.assertRaisesRegex(operations.OperationError,"ingress CIDR or prefix-list"):
            lifecycle.verify_maintenance(IsolationAws([{"GroupId":"sg-a","IsEgress":False,"PrefixListId":"pl-123"}]),o,True)
        with self.assertRaisesRegex(operations.OperationError,"outside the target VPC"):
            lifecycle.verify_maintenance(IsolationAws([{"GroupId":"sg-a","IsEgress":False,"ReferencedGroupInfo":{"GroupId":"sg-cross"}}],extra_groups=("sg-cross",)),o,True)
        with self.assertRaisesRegex(operations.OperationError,"internet-facing load balancer"):
            lifecycle.verify_maintenance(IsolationAws(lbs=[{"VpcId":"vpc-1","Scheme":"internet-facing","LoadBalancerArn":"arn:public"}]),o,True)
        with self.assertRaisesRegex(operations.OperationError,"cannot approve"):
            lifecycle.prove_acceptance(IsolationAws(),o,None,lease_end="2099-01-01T00:00:00+00:00",owner="00000000-0000-0000-0000-000000000001")
        with self.assertRaisesRegex(operations.OperationError,"cannot approve"):
            lifecycle.verify_maintenance(IsolationAws(),o,False)

    def test_start_keeps_the_revision_cd_deployed_last(self):
        arn=lambda family,revision: f"arn:aws:ecs:ap-southeast-1:123456789012:task-definition/{family}:{revision}"
        o={"ecs":{"cluster_arn":"arn:cluster","service_names":{k:k for k in operations.KEYS},
                  "task_definition_arns":{k:arn(k,1) for k in operations.KEYS}}}
        class ServicesAws:
            def __init__(self,**overrides):
                self.services={k:{"desiredCount":0,"taskDefinition":arn(k,1)} for k in operations.KEYS}
                for key,value in overrides.items(): self.services[key.replace("_","-")].update(value)
                self.updates=[]; self.waits=[]; self.scaling=[]
            def json(self,args,**kwargs):
                if args[1]=="describe-services": return {"services":[self.services[args[args.index("--services")+1]]]}
                if args[1]=="update-service": self.updates.append(args); return {}
                if args[1]=="describe-scalable-targets": return {"ScalableTargets":[{}] if args[-1].endswith("/order-service") else []}
                raise AssertionError(args)
            def call(self,args,**kwargs): (self.waits if args[1]=="wait" else self.scaling).append(args[-1]); return ""
        # order-service was updated by CD and then stopped; cart-service was updated by CD and is still running.
        aws=ServicesAws(order_service={"taskDefinition":arn("order-service",7)},
                        cart_service={"taskDefinition":arn("cart-service",4),"desiredCount":1})
        with contextlib.redirect_stdout(io.StringIO()) as out:
            lifecycle.start_services(aws,o,10)
        started=[u[u.index("--service")+1] for u in aws.updates]
        self.assertEqual((started[0],started[-1],len(started)),("discovery-service","gateway-service",9))
        self.assertNotIn("cart-service",started)
        self.assertEqual([u[u.index("--service")+1] for u in aws.updates if u[u.index("--desired-count")+1]=="2"],["product-service"])
        self.assertTrue(all("--task-definition" not in u for u in aws.updates))
        self.assertEqual(len(aws.waits),10)
        self.assertLess(aws.waits.index("assistant-service"), aws.waits.index("gateway-service"))
        self.assertEqual(len(aws.scaling),1); self.assertNotIn("true",aws.scaling[0])  # auto scaling resumes where there is a target
        self.assertIn("order-service:7",out.getvalue()); self.assertNotIn("product-service",out.getvalue())
        foreign=ServicesAws(discovery_service={"taskDefinition":arn("something-else",1)})
        with self.assertRaisesRegex(operations.OperationError,"another family"):
            lifecycle.start_services(foreign,o,10)
        self.assertEqual(foreign.updates,[])

    def test_lifecycle_output_contract_accepts_ssm_and_rejects_fake_domain_or_origin(self):
        names=operations.KEYS+("payment-simulator",)
        account="123456789012"
        o={"aws_account_id":account,"image_release":"a"*40,"image_digests":{n:"sha256:"+"b"*64 for n in names},
           "bootstrap_image_digest":"sha256:"+"c"*64,"region":"ap-southeast-1","enable_applications":True,
           "access_mode":"ssm","hosts":{"d":{"instance_id":"i-target","private_ip":"10.42.1.40"}},
           "domain_name":None,"edge":{"api_origin":"https://localhost:8443","pay_origin":"https://localhost:8444",
             "alb_arn":None,"listener_arn":None,"maintenance_rule_arn":None,"ssm_target_instance_id":"i-target",
             "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal"},
             "public_ingress_security_group_ids":["sg-a","sg-b","sg-c"],"vpc_id":"vpc-1"},
           "ecs":{"service_names":{k:k for k in operations.KEYS},
             "task_definition_arns":{k:f"arn:aws:ecs:ap-southeast-1:{account}:task-definition/{k}:1" for k in operations.KEYS},
             "security_group_ids":{k:"sg-task" for k in operations.KEYS},"bootstrap_security_group_id":"sg-bootstrap",
             "cluster_arn":f"arn:aws:ecs:ap-southeast-1:{account}:cluster/main"},
           "image_repositories":{n:"repository" for n in names},"rds":{"identifier":"db"},
           "observability":{"enabled":False,"probe_enabled":False,"expectation_parameter_name":"/operations/expectation","probe_function_name":None,"alarm_names":[]}}
        lifecycle.validate_outputs(o)
        bad={**o,"domain_name":"shop.example.net"}
        with self.assertRaisesRegex(operations.OperationError,"absent or null"):
            lifecycle.validate_outputs(bad)
        bad={**o,"edge":{**o["edge"],"api_origin":"https://api.example.net"}}
        with self.assertRaisesRegex(operations.OperationError,"exact loopback HTTPS"):
            lifecycle.validate_outputs(bad)

    def test_lifecycle_cloudfront_outputs_require_real_domain_and_private_http_origin(self):
        names=operations.KEYS+("payment-simulator",)
        account="123456789012"
        o={"aws_account_id":account,"image_release":"a"*40,"image_digests":{n:"sha256:"+"b"*64 for n in names},
           "bootstrap_image_digest":"sha256:"+"c"*64,"region":"ap-southeast-1","enable_applications":True,
           "access_mode":"cloudfront","hosts":{"d":{"instance_id":"i-target","private_ip":"10.42.1.40"}},
           "domain_name":None,"edge":{"api_origin":"https://d123abc.cloudfront.net","pay_origin":"https://d123abc.cloudfront.net",
             "cloudfront_domain_name":"d123abc.cloudfront.net","cloudfront_distribution_id":"E123ABC","vpc_origin_id":"vo-123",
             "alb_arn":"arn:alb","alb_scheme":"internal","listener_arn":"arn:http80","listener_port":80,"maintenance_rule_arn":"arn:rule","maintenance_priority":1,
             "gateway_target_group_arn":"arn:gateway","alb_security_group_id":"sg-alb",
             "ssm_target_instance_id":"i-target","ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal"}},
           "ecs":{"service_names":{k:k for k in operations.KEYS},
             "task_definition_arns":{k:f"arn:aws:ecs:ap-southeast-1:{account}:task-definition/{k}:1" for k in operations.KEYS},
             "security_group_ids":{k:"sg-task" for k in operations.KEYS},"bootstrap_security_group_id":"sg-bootstrap",
             "cluster_arn":f"arn:aws:ecs:ap-southeast-1:{account}:cluster/main"},
           "image_repositories":{n:"repository" for n in names},"rds":{"identifier":"db"},
           "observability":{"enabled":False,"probe_enabled":True,"expectation_parameter_name":"/operations/expectation","probe_function_name":"probe","alarm_names":[]}}
        lifecycle.validate_outputs(o)
        for patch in ({"cloudfront_domain_name":"attacker.example"},
                      {"api_origin":"https://other.cloudfront.net"},
                      {"listener_port":443},
                      {"alb_scheme":"internet-facing"},
                      {"ssm_remote_hosts":{"gateway":"arbitrary.internal","simulator":"payment-service.ecommerce.internal"}}):
            broken={**o,"edge":{**o["edge"],**patch}}
            with self.assertRaises(operations.OperationError):
                lifecycle.validate_outputs(broken)



    def test_api_gateway_outputs_and_path_wide_gate_reject_forgery(self):
        from scripts.aws.tests.test_deploy import outputs as deploy_outputs
        o=deploy_outputs()
        o.update({"access_mode":"api_gateway","domain_name":None})
        o["edge"]={
            "api_gateway_id":"ybgsjo6u0k","api_gateway_endpoint":"https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com",
            "api_gateway_vpc_link_id":"vpclink-1","api_gateway_integration_id":"integration-1",
            "api_gateway_stage_name":"$default","api_gateway_vpc_link_security_group_id":"sg-vpc-link",
            "api_origin":"https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com",
            "pay_origin":"https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com",
            "alb_arn":"arn:alb","alb_scheme":"internal","listener_arn":"arn:http80","listener_port":80,
            "maintenance_rule_arn":"arn:rule","maintenance_priority":1,"gateway_target_group_arn":"arn:gateway",
            "alb_security_group_id":"sg-alb","vpc_id":"vpc-1",
            "trusted_cidrs":["10.42.0.0/16"],"ssm_target_instance_id":o["hosts"]["d"]["instance_id"],
            "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal"}}
        lifecycle.validate_outputs(o)
        for key,value in (("api_gateway_endpoint","https://internal.example"),
                          ("api_gateway_endpoint","https://other123.execute-api.ap-southeast-1.amazonaws.com"),
                          ("api_origin","http://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com"),
                          ("alb_scheme","internet-facing"),("api_gateway_stage_name","stage")):
            bad={**o,"edge":{**o["edge"],key:value}}
            with self.subTest(key=key),self.assertRaises(operations.OperationError):
                lifecycle.validate_outputs(bad)
        r={"RuleArn":"arn:rule","ListenerArn":"arn:http80","Priority":"1",
           "Conditions":[{"Field":"path-pattern","Values":["/api/*"]}],
           "Actions":[{"Type":"fixed-response","FixedResponseConfig":{"StatusCode":"503"}}]}
        with self.assertRaisesRegex(operations.OperationError,"path condition"):
            lifecycle.verify_maintenance_rule(r,o)
if __name__ == "__main__":
    unittest.main()
