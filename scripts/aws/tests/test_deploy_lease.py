import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

from scripts.aws.tests.test_deploy import ACCOUNT, REGION, outputs

DEPLOY = Path(__file__).resolve().parents[1] / "deploy.py"


class DeployLeaseCliTests(unittest.TestCase):
    def run_deploy(self, hours, *, end_delta=timedelta(hours=200), forecast=100):
        with tempfile.TemporaryDirectory(prefix="fake-deploy-lease-") as temp:
            root = Path(temp)
            now = datetime.now(timezone.utc)
            values = outputs()
            values["project_start_at"] = (now - timedelta(hours=1)).isoformat()
            values["project_end_at"] = (now + end_delta).isoformat()
            values["forecast_total_usd"] = forecast
            values["edge"].update({"listener_arn": "arn:listener", "maintenance_priority": 1})
            terraform = root / "outputs.json"
            terraform.write_text(json.dumps({key: {"value": value} for key, value in values.items()}))
            manifest = {
                "release": values["image_release"], "account": ACCOUNT, "region": REGION,
                "images": {name: {"repository": values["image_repositories"][name], "digest": digest}
                           for name, digest in values["image_digests"].items()},
                "bootstrap": {"repository": values["bootstrap_repository"], "digest": values["bootstrap_image_digest"]},
            }
            manifest_file = root / "manifest.json"
            manifest_file.write_text(json.dumps(manifest))
            fake_bin = root / "bin"
            fake_bin.mkdir()
            calls = root / "calls.jsonl"
            lock_body = root / "lock.json"
            fake_aws = fake_bin / "aws"
            fake_aws.write_text("""#!/usr/bin/env python3
import json, os, pathlib, sys
args=sys.argv[1:]
with open(os.environ['FAKE_CALLS'], 'a') as f: f.write(json.dumps(args)+'\\n')
while args and args[0] in ('--region','--profile'):
    args=args[2:]
if args[:2] == ['sts','get-caller-identity']:
    print(json.dumps({'Account':os.environ['FAKE_ACCOUNT'],'Arn':'arn:aws:sts::'+os.environ['FAKE_ACCOUNT']+':assumed-role/test/operator'}))
elif args[:2] == ['s3api','put-object']:
    body=pathlib.Path(args[args.index('--body')+1]).read_text()
    pathlib.Path(os.environ['FAKE_LOCK']).write_text(body)
    print(json.dumps({'ETag':'"lock-etag"'}))
elif args[:2] == ['elbv2','describe-rules']:
    domain=os.environ['FAKE_DOMAIN']
    print(json.dumps({'Rules':[{'RuleArn':'arn:rule','ListenerArn':'arn:listener','Priority':'1','Conditions':[{'Field':'host-header','Values':['api.'+domain,'pay.'+domain]}],'Actions':[{'Type':'fixed-response','FixedResponseConfig':{'StatusCode':'503'}}]}]}))
elif args[:2] == ['s3','cp']:
    print(pathlib.Path(os.environ['FAKE_MANIFEST']).read_text())
elif args[:2] == ['ecs','describe-services']:
    print(json.dumps({'services':[{'desiredCount':0,'runningCount':0,'pendingCount':0}]}))
elif args[:2] == ['ecs','list-tasks']:
    print(json.dumps({'taskArns':[]}))
elif args[:2] == ['rds','describe-db-instances']:
    print(json.dumps({'DBInstances':[{'DBInstanceStatus':'available'}]}))
elif args[:2] == ['ssm','get-parameter']:
    domain=os.environ['FAKE_DOMAIN']
    print(json.dumps({'Parameter':{'Value':json.dumps({'version':1,'state':'maintenance','owner':'00000000-0000-0000-0000-000000000001','release':'b'*40,'account':os.environ['FAKE_ACCOUNT'],'region':'ap-southeast-1','api_origin':'https://api.'+domain,'active_from':None,'ends_at':None})}}))
elif args[:2] == ['ssm','put-parameter']:
    print(json.dumps({'Version':1}))
elif args[:2] == ['ecs','run-task']:
    print(json.dumps({'tasks':[],'failures':[{'reason':'test stops after lease write'}]}))
elif args[:2] == ['s3api','get-object']:
    key=args[args.index('--key')+1]
    if key != 'operations/environment.lock': raise SystemExit(7)
    pathlib.Path(args[args.index('--key')+2]).write_text(pathlib.Path(os.environ['FAKE_LOCK']).read_text())
    print('{}')
elif args[:2] == ['s3api','delete-object']:
    print('{}')
else:
    raise SystemExit(8)
""")
            fake_aws.chmod(0o755)
            evidence = root / "evidence"
            env = os.environ.copy()
            env.update({"PATH": str(fake_bin) + os.pathsep + env["PATH"], "FAKE_CALLS": str(calls),
                        "FAKE_LOCK": str(lock_body), "FAKE_MANIFEST": str(manifest_file),
                        "FAKE_ACCOUNT": ACCOUNT, "FAKE_DOMAIN": values["domain_name"]})
            result = subprocess.run([sys.executable, str(DEPLOY), "--outputs", str(terraform), "--evidence-dir", str(evidence),
                                     "--hours", str(hours), "--timeout", "1"], env=env, text=True, capture_output=True, timeout=15)
            recorded = [json.loads(line) for line in calls.read_text().splitlines()] if calls.exists() else []
            return result, recorded, values

    def test_invalid_hours_and_forecast_fail_before_any_aws_call(self):
        for hours in (0, 169):
            with self.subTest(hours=hours):
                result, calls, _ = self.run_deploy(hours)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("1..168", result.stderr)
                self.assertEqual(calls, [])
        result, calls, _ = self.run_deploy(1, forecast=180.01)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("forecast", result.stderr)
        self.assertEqual(calls, [])

    def test_project_end_rejects_lease_before_any_aws_call(self):
        result, calls, _ = self.run_deploy(1, end_delta=timedelta(minutes=30))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("outside approved project window", result.stderr)
        self.assertEqual(calls, [])

    def test_one_and_168_hour_leases_are_written_once_before_bootstrap_writer(self):
        for hours in (1, 168):
            with self.subTest(hours=hours):
                result, calls, values = self.run_deploy(hours)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("one-off ECS task could not be started", result.stderr)
                lease_indices = [i for i, args in enumerate(calls) if args[:2] == ["--region", REGION] and "ssm" in args and "put-parameter" in args and args[args.index("--name") + 1] == "/ecommerce/cloud-course/operations/lease"]
                run_indices = [i for i, args in enumerate(calls) if "ecs" in args and "run-task" in args]
                self.assertEqual(len(lease_indices), 1)
                self.assertEqual(len(run_indices), 1)
                self.assertLess(lease_indices[0], run_indices[0])
                lease_args = calls[lease_indices[0]]
                lease = json.loads(lease_args[lease_args.index("--value") + 1])
                self.assertEqual(lease["hours"], hours)
                self.assertEqual(lease["release"], values["image_release"])
                self.assertLessEqual(datetime.fromisoformat(lease["ends_at"]), datetime.fromisoformat(values["project_end_at"]))


if __name__ == "__main__":
    unittest.main()
