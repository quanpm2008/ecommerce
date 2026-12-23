import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "scripts/aws/release.sh"
RELEASE = "d" * 40
ACCOUNT = "123456789012"
REGION = "ap-southeast-1"
DIGEST = "sha256:" + "9" * 64


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="fake-release-cli-")
        self.path = Path(self.tmp.name)
        self.bin = self.path / "bin"
        self.bin.mkdir()
        self.capture = self.path / "capture"
        self.capture.mkdir()
        self.log = self.path / "calls.jsonl"
        self._install_fake_cli()
        self.outputs = self.path / "terraform-output.json"
        names = ("discovery-service", "gateway-service", "identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service", "assistant-service", "payment-simulator")
        roles = ("identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "assistant_app", "simulator_app")
        doc = {
            "region": {"value": REGION}, "aws_account_id": {"value": ACCOUNT}, "forecast_total_usd": {"value": 125},
            "project_start_at": {"value": "2026-01-01T00:00:00Z"}, "project_end_at": {"value": "2099-12-31T00:00:00Z"},
            "enable_applications": {"value": False}, "image_release": {"value": RELEASE}, "artifacts_bucket": {"value": "private-artifacts"},
            "domain_name": {"value": "shop.uet.edu.vn"}, "rds_ca_bundle_base64": {"value": "Y2EtZml4dHVyZQ=="},
            "bootstrap_runtime_secret_arns": {"value": {r: f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{r}" for r in roles}},
            "runtime_secret_arns": {"value": {n: {"password": f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{n}/password"} for n in names if n not in ("discovery-service", "gateway-service", "payment-simulator")}},
            "image_repositories": {"value": {n: f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/{n}" for n in names}},
            "bootstrap_repository": {"value": f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/bootstrap"},
            "observability": {"value": {"image_repositories": {
                kind: f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/observability-{kind}"
                for kind in ("sanitizer", "cwagent")
            }}},
        }
        self.outputs.write_text(json.dumps(doc))
        self.env = os.environ.copy()
        self.env.update({"PATH": str(self.bin) + os.pathsep + self.env["PATH"], "FAKE_CALL_LOG": str(self.log), "CAPTURE_DIR": str(self.capture), "RELEASE_SHA": RELEASE})

    def tearDown(self):
        self.tmp.cleanup()

    def _executable(self, name, body):
        path = self.bin / name
        path.write_text("#!/usr/bin/env python3\n" + body)
        path.chmod(0o755)

    def _install_fake_cli(self):
        self._executable("git", """
import os, sys
if sys.argv[1:] == ['-C', sys.argv[2], 'rev-parse', 'HEAD']:
    print(os.environ['RELEASE_SHA'])
elif sys.argv[1:] == ['-C', sys.argv[2], 'status', '--porcelain', '--untracked-files=all']:
    print(os.environ.get('FAKE_DIRTY', ''), end='')
else: raise SystemExit(3)
""")
        self._executable("docker", """
import json, os, sys
with open(os.environ['FAKE_CALL_LOG'], 'a') as f: f.write(json.dumps(['docker', *sys.argv[1:]])+'\\n')
if sys.argv[1:2] == ['login']: sys.stdin.read()
""")
        self._executable("aws", """
import json, os, sys
args=sys.argv[1:]
with open(os.environ['FAKE_CALL_LOG'], 'a') as f: f.write(json.dumps(['aws', *args])+'\\n')
while args and args[0] in ('--region','--profile'):
    args=args[2:]
if args[:2] == ['sts','get-caller-identity']:
    print(json.dumps({'Account':os.environ.get('FAKE_ACCOUNT','123456789012'),'Arn':'arn:aws:sts::123456789012:assumed-role/test/operator'}))
elif args[:2] == ['ecr','get-login-password']:
    print('fake-password')
elif args[:2] == ['ecr','describe-images']:
    print('sha256:'+'9'*64)
elif args[:2] == ['s3api','put-object']:
    key=args[args.index('--key')+1]; body=args[args.index('--body')+1]
    with open(os.path.join(os.environ['CAPTURE_DIR'], key.replace('/','_')), 'wb') as f: f.write(open(body,'rb').read())
    print(json.dumps({'ETag':'"immutable"'}))
else: raise SystemExit(4)
""")

    def run_release(self, output=None, release=RELEASE, env=None, secret_arns=None):
        command = ["bash", str(SCRIPT), "--outputs", str(output or self.outputs), "--release", release]
        if secret_arns:
            command.extend(["--secret-arns", str(secret_arns)])
        return subprocess.run(command, env=env or self.env, text=True, capture_output=True, timeout=30)

    def test_publishes_application_bootstrap_and_pinned_collector_images(self):
        result = self.run_release()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = [json.loads(line) for line in self.log.read_text().splitlines()]
        builds = [row for row in calls if row[0:2] == ["docker", "build"]]
        pushes = [row for row in calls if row[0:2] == ["docker", "push"]]
        self.assertEqual(len(builds), 14)
        self.assertEqual(len(pushes), 14)
        self.assertTrue(all(any(RELEASE in arg for arg in row) for row in pushes))
        self.assertEqual(builds[-3][-1], str(ROOT))
        instrumented = {Path(row[-1]).name for row in builds if any(a.startswith("ADOT_SHA256=") for a in row)}
        self.assertIn("assistant-service", instrumented)
        self.assertTrue(all(any(a.startswith("BASE_IMAGE=") and "@sha256:" in a for a in row)
                            for row in builds[-2:]))
        image_queries = [row for row in calls if row[:2] == ["aws", "--region"] and "describe-images" in row]
        self.assertTrue(all(row[row.index("--repository-name") + 1].startswith("ecommerce/") for row in image_queries))
        manifest_file = self.capture / f"releases_{RELEASE}_manifest.json"
        manifest = json.loads(manifest_file.read_text())
        self.assertEqual(manifest["release"], RELEASE)
        self.assertEqual(manifest["account"], ACCOUNT)
        self.assertEqual(set(manifest["images"]), set(json.loads(self.outputs.read_text())["image_repositories"]["value"]))
        self.assertEqual(instrumented, set(manifest["images"]) - {"payment-simulator"})
        self.assertEqual(manifest["bootstrap"]["digest"], DIGEST)
        self.assertEqual(manifest["observability_images"], {
            kind: {"repository": repo, "digest": DIGEST}
            for kind, repo in json.loads(self.outputs.read_text())["observability"]["value"]["image_repositories"].items()
        })
        self.assertEqual((self.capture / f"runtime_d_{RELEASE}_SHA256SUMS").read_text().splitlines().__len__(), 2)
        put_calls = [row for row in calls if row[:2] == ["aws", "--region"] and "s3api" in row]
        self.assertEqual(len(put_calls), 4)
        self.assertTrue(all(row[row.index("--if-none-match") + 1] == "*" for row in put_calls))

    def test_release_sha_mismatch_stops_before_aws_or_docker(self):
        result = self.run_release(release="e" * 40)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("does not match", result.stderr)
        self.assertFalse(self.log.exists())


    def test_ssm_release_accepts_exact_private_contract_and_rejects_wrong_target_or_origin(self):
        doc=json.loads(self.outputs.read_text())
        doc["access_mode"]={"value":"ssm"}
        doc["domain_name"]={"value":None}
        doc["hosts"]={"value":{"d":{"instance_id":"i-target"}}}
        doc["edge"]={"value":{"api_origin":"https://localhost:8443","pay_origin":"https://localhost:8444",
                             "ssm_target_instance_id":"i-target","alb_arn":None,"listener_arn":None}}
        path=self.path/"ssm.json"
        path.write_text(json.dumps(doc))
        result=self.run_release(output=path)
        self.assertEqual(result.returncode,0,result.stderr)
        self.log.unlink()
        doc["edge"]["value"]["pay_origin"]="https://public.example"
        path.write_text(json.dumps(doc))
        result=self.run_release(output=path)
        self.assertNotEqual(result.returncode,0)
        self.assertIn("SSM access requires",result.stderr)
        self.assertFalse(self.log.exists())
        doc["edge"]["value"]["pay_origin"]="https://localhost:8444"
        doc["edge"]["value"]["ssm_target_instance_id"]="i-wrong"
        path.write_text(json.dumps(doc))
        result=self.run_release(output=path)
        self.assertNotEqual(result.returncode,0)
        self.assertFalse(self.log.exists())
    def test_cloudfront_release_accepts_private_origin_and_rejects_public_or_forged_origin(self):
        doc = json.loads(self.outputs.read_text())
        doc["access_mode"] = {"value": "cloudfront"}
        doc["domain_name"] = {"value": None}
        edge = {
            "cloudfront_domain_name": "d123test.cloudfront.net",
            "api_origin": "https://d123test.cloudfront.net",
            "pay_origin": "https://d123test.cloudfront.net",
            "alb_scheme": "internal", "listener_port": 80, "maintenance_priority": 1,
            **{key: "fixture-" + key for key in (
                "cloudfront_distribution_id", "vpc_origin_id", "alb_arn", "alb_security_group_id",
                "listener_arn", "maintenance_rule_arn", "gateway_target_group_arn")},
        }
        doc["edge"] = {"value": edge}
        path = self.path / "cloudfront.json"
        path.write_text(json.dumps(doc))
        result = self.run_release(output=path)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.log.unlink()
        for key, value in (("alb_scheme", "internet-facing"), ("listener_port", 443),
                           ("maintenance_rule_arn", None), ("api_origin", "http://d123test.cloudfront.net"),
                           ("cloudfront_domain_name", "d123test.cloudfront.net.attacker.test")):
            with self.subTest(key=key):
                bad = {**doc, "edge": {"value": {**edge, key: value}}}
                path.write_text(json.dumps(bad))
                result = self.run_release(output=path)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("CloudFront access requires", result.stderr)
                self.assertFalse(self.log.exists())


    def test_api_gateway_release_preflight_accepts_exact_contract_and_rejects_forged_origin(self):
        doc=json.loads(self.outputs.read_text())
        doc["access_mode"]={"value":"api_gateway"}
        doc["domain_name"]={"value":None}
        endpoint="https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com"
        doc["hosts"]={"value":{"d":{"instance_id":"i-target"}}}
        edge={
            "api_gateway_id":"ybgsjo6u0k","api_gateway_endpoint":endpoint,"api_gateway_vpc_link_id":"vpclink-1",
            "api_gateway_integration_id":"integration-1","api_gateway_stage_name":"$default",
            "api_gateway_vpc_link_security_group_id":"sg-vpc-link","api_origin":endpoint,"pay_origin":endpoint,
            "alb_arn":"arn:alb","alb_scheme":"internal","listener_arn":"arn:http80","listener_port":80,
            "maintenance_rule_arn":"arn:rule","maintenance_priority":1,"gateway_target_group_arn":"arn:gateway",
            "alb_security_group_id":"sg-alb","vpc_id":"vpc-1",
            "ssm_target_instance_id":"i-target",
            "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal"},
            "trusted_cidrs":["10.42.0.0/16"]}
        doc["edge"]={"value":edge}
        path=self.path/"api-gateway.json"
        path.write_text(json.dumps(doc))
        result=self.run_release(output=path)
        self.assertEqual(result.returncode,0,result.stderr)
        self.log.unlink()
        for key,value in (("api_gateway_endpoint","https://internal.example"),
                          ("api_gateway_endpoint","https://other123.execute-api.ap-southeast-1.amazonaws.com"),
                          ("api_origin","https://other.execute-api.ap-southeast-1.amazonaws.com"),
                          ("alb_scheme","internet-facing")):
            with self.subTest(key=key):
                bad={**doc,"edge":{"value":{**edge,key:value}}}
                path.write_text(json.dumps(bad))
                result=self.run_release(output=path)
                self.assertNotEqual(result.returncode,0)
                self.assertIn("API Gateway access requires",result.stderr)
                self.assertFalse(self.log.exists())
    def test_enabled_infra_can_republish_without_changing_ecs(self):
        doc = json.loads(self.outputs.read_text())
        doc["enable_applications"]["value"] = True
        path = self.path / "enabled.json"
        path.write_text(json.dumps(doc))
        result = self.run_release(output=path)
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = [json.loads(line) for line in self.log.read_text().splitlines()]
        self.assertEqual(len([row for row in calls if row[:2] == ["docker", "build"]]), 14)

    def test_fresh_infra_uses_bootstrap_secret_arn_file_handoff(self):
        doc = json.loads(self.outputs.read_text())
        doc["bootstrap_runtime_secret_arns"]["value"] = {}
        doc["runtime_secret_arns"]["value"] = {}
        path = self.path / "fresh.json"
        path.write_text(json.dumps(doc))
        arn_file = self.path / "secret-arns.json"
        arn_file.write_text(json.dumps({
            "db_password_parameter_arns": doc["bootstrap_runtime_secret_arns"]["value"] or {
                role: f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{role}"
                for role in ("identity_app","product_app","cart_app","order_app","payment_app","finance_app","notification_app","assistant_app","simulator_app")
            },
            "runtime_secret_arns": doc["runtime_secret_arns"]["value"] or {
                name: {"secret": f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{name}/secret"}
                for name in ("identity-service","product-service","cart-service","order-service","payment-service","finance-service","notification-service","assistant-service")
            },
        }))
        result = self.run_release(output=path, secret_arns=arn_file)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len([row for row in map(json.loads, self.log.read_text().splitlines()) if row[:2] == ["docker", "build"]]), 14)

    def test_dirty_checkout_blocks_publication(self):
        env = self.env.copy()
        env["FAKE_DIRTY"] = " M source.java"
        result = self.run_release(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("dirty or untracked", result.stderr)
        self.assertFalse(self.log.exists())

    def test_wrong_caller_account_blocks_ecr_actions(self):
        env = self.env.copy()
        env["FAKE_ACCOUNT"] = "999999999999"
        result = self.run_release(env=env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("differs from Terraform", result.stderr)
        calls = [json.loads(line) for line in self.log.read_text().splitlines()]
        self.assertEqual(len(calls), 1)
        self.assertIn("sts", calls[0])


if __name__ == "__main__":
    unittest.main()
