import json
import base64
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "scripts/aws/bootstrap-secrets.py"


FAKE_AWS = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
args = sys.argv[1:]
state_path = Path(os.environ["FAKE_SSM_STATE"])
state = json.loads(state_path.read_text()) if state_path.exists() else {}
if args[:2] != ["ssm", "get-parameter"] and args[:2] != ["ssm", "put-parameter"]:
    print("invalid", file=sys.stderr); raise SystemExit(2)
name = args[args.index("--name") + 1]
if args[1] == "get-parameter":
    if name not in state:
        print("ParameterNotFound", file=sys.stderr); raise SystemExit(254)
    value = state[name]
    print(json.dumps({"Parameter": {"Name": name, "ARN": "arn:aws:ssm:ap-southeast-1:123456789012:parameter" + name, "Value": value}}))
else:
    if name in state:
        print("ParameterAlreadyExists", file=sys.stderr); raise SystemExit(1)
    raw = args[args.index("--value") + 1]
    if not raw.startswith("file://"):
        raise SystemExit(3)
    state[name] = Path(raw[7:]).read_text()
    state_path.write_text(json.dumps(state))
    print(json.dumps({"Version": 1}))
'''


class BootstrapSecretsTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="bootstrap-secrets-test-")
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.bin = self.directory / "bin"
        self.bin.mkdir()
        aws = self.bin / "aws"
        aws.write_text(FAKE_AWS)
        aws.chmod(0o700)
        docker = self.bin / "docker"
        docker.write_text("#!" + sys.executable + "\n" + '''import os,sys
from pathlib import Path
if os.environ.get("FAKE_KAFKA_FAIL") or sys.argv[-1] != "random-uuid":
 raise SystemExit(1)
with Path(os.environ["FAKE_KAFKA_GENERATED"]).open("a") as marker:
 marker.write("generated\\n")
print("MkU3OEVBNTcwNTJENDM2Qk")
''')
        docker.chmod(0o700)
        self.generated = self.directory / "generated"
        self.state = self.directory / "ssm.json"
        self.state.write_text(json.dumps({
            "/ecommerce/cloud-course/services/assistant-service/assistant.llm.api-key": "operator-provided-fixture",
        }))
        self.env = os.environ.copy()
        self.env.update({"PATH": str(self.bin) + os.pathsep + self.env["PATH"],
                         "FAKE_SSM_STATE": str(self.state), "FAKE_KAFKA_GENERATED": str(self.generated)})

    def run_bootstrap(self, *, initialize_kafka=True):
        args = [sys.executable, str(SCRIPT), "--region", "ap-southeast-1"]
        if initialize_kafka:
            args.append("--initialize-kafka")
        return subprocess.run(args, env=self.env, capture_output=True, text=True, timeout=60)

    def test_secure_values_are_generated_reused_and_only_arns_are_emitted(self):
        first = self.run_bootstrap()
        self.assertEqual(first.returncode, 0, first.stderr)
        result = json.loads(first.stdout)
        self.assertEqual(set(result), {"db_password_parameter_arns", "runtime_secret_arns", "kafka_cluster_id_parameter_arn"})
        db = result["db_password_parameter_arns"]
        self.assertEqual(set(db), {"identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "simulator_app", "assistant_app"})
        runtime = result["runtime_secret_arns"]
        self.assertNotIn("payment-simulator", runtime)
        self.assertEqual(runtime["assistant-service"]["spring.datasource.password"], db["assistant_app"])
        self.assertTrue(runtime["assistant-service"]["assistant.llm.api-key"].endswith("/assistant-service/assistant.llm.api-key"))
        self.assertEqual(runtime["identity-service"]["identity.internal.clients.assistant-service"],
                         runtime["assistant-service"]["assistant.internal.service-token"])
        self.assertIn("payment.vnpay.tmn-code", runtime["payment-service"])
        self.assertIn("payment.vnpay.hash-secret", runtime["payment-service"])
        self.assertEqual(runtime["identity-service"]["identity.internal.clients.order-service"], runtime["order-service"]["order.identity.service-token"])
        order, finance = runtime["order-service"], runtime["finance-service"]
        self.assertEqual(order["order.finance.service-token"], finance["finance.internal.tokens.order"])
        self.assertEqual(finance["finance.order.credential"], order["order.internal.tokens.finance"])
        self.assertNotEqual(order["order.finance.service-token"], finance["finance.order.credential"])
        identity = runtime["identity-service"]
        for service, config in (("order", order), ("finance", finance)):
            self.assertEqual(config[f"{service}.internal.tokens.identity"], identity["identity.obligations.service-token"])
            self.assertEqual(config[f"{service}.identity.service-token"], identity[f"identity.internal.clients.{service}-service"])
            self.assertNotEqual(config[f"{service}.internal.tokens.identity"], config[f"{service}.identity.service-token"])
        persisted = json.loads(self.state.read_text())
        self.assertEqual(len(persisted), len(set(persisted)))
        for name, secret in persisted.items():
            if not name.endswith("/username"):
                self.assertNotIn(secret, first.stdout + first.stderr)
        key = persisted["/ecommerce/cloud-course/services/identity-service/identity.token.signing-key"]
        self.assertTrue(key.startswith("-----BEGIN PRIVATE KEY-----\n"))
        self.assertNotIn("RSA PRIVATE KEY", key)
        quote_key = persisted["/ecommerce/cloud-course/services/order-service/order.checkout.quote-key"]
        self.assertGreaterEqual(len(base64.b64decode(quote_key, validate=True)), 32)
        second = self.run_bootstrap()
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual(json.loads(second.stdout), result)
        self.assertEqual(json.loads(self.state.read_text()), persisted)
        self.assertEqual(self.generated.read_text(), "generated\n")

    def test_missing_gemini_key_fails_without_generating_or_publishing_a_value(self):
        self.state.write_text("{}")
        result = self.run_bootstrap()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("rerun with --prompt", result.stderr)
        self.assertEqual(json.loads(self.state.read_text()), {})

    def test_legacy_finance_pair_keeps_both_credentials_without_rotation(self):
        prefix = "/ecommerce/cloud-course/services/"
        forward = prefix + "finance-service/finance.internal.tokens.order"
        reverse = prefix + "order-service/order.finance.service-token"
        self.state.write_text(json.dumps({
            forward: "to-finance",
            reverse: "to-order",
            "/ecommerce/cloud-course/services/assistant-service/assistant.llm.api-key": "operator-provided-fixture",
        }))
        result = self.run_bootstrap()
        self.assertEqual(result.returncode, 0, result.stderr)
        runtime = json.loads(result.stdout)["runtime_secret_arns"]
        order, finance = runtime["order-service"], runtime["finance-service"]
        self.assertEqual(order["order.finance.service-token"], finance["finance.internal.tokens.order"])
        self.assertEqual(finance["finance.order.credential"], order["order.internal.tokens.finance"])
        stored = json.loads(self.state.read_text())
        self.assertEqual(stored[order["order.finance.service-token"].split(":parameter")[1]], "to-finance")
        self.assertEqual(stored[finance["finance.order.credential"].split(":parameter")[1]], "to-order")

    def test_shared_parameter_conflict_fails_closed(self):
        state = {
            "/ecommerce/cloud-course/d/kafka/cluster-id": "MkU3OEVBNTcwNTJENDM2Qk",
            "/ecommerce/cloud-course/services/identity-service/identity.internal.clients.cart-service": "old-one",
            "/ecommerce/cloud-course/services/cart-service/cart.internal.service-token": "old-two",
            "/ecommerce/cloud-course/services/assistant-service/assistant.llm.api-key": "operator-provided-fixture",
        }
        self.state.write_text(json.dumps(state))
        result = self.run_bootstrap()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("shared credential parameters disagree", result.stderr)
        self.assertNotIn("old-one", result.stdout + result.stderr)


    def test_missing_kafka_id_requires_fresh_storage_authorization(self):
        before = self.state.read_bytes()
        result = self.run_bootstrap(initialize_kafka=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("fresh-storage inventory", result.stderr)
        self.assertEqual(self.state.read_bytes(), before)
        self.assertFalse(self.generated.exists())

    def test_kafka_generator_failure_never_publishes_an_identity(self):
        before = self.state.read_bytes()
        self.env["FAKE_KAFKA_FAIL"] = "1"
        result = self.run_bootstrap()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("could not generate a valid cluster ID", result.stderr)
        self.assertEqual(self.state.read_bytes(), before)

    def test_existing_kafka_id_is_reused_without_running_generator(self):
        existing = {
            "/ecommerce/cloud-course/d/kafka/cluster-id": "MkU3OEVBNTcwNTJENDM2Qk",
            "/ecommerce/cloud-course/services/assistant-service/assistant.llm.api-key": "operator-provided-fixture",
        }
        self.state.write_text(json.dumps(existing))
        self.env["FAKE_KAFKA_FAIL"] = "1"
        result = self.run_bootstrap(initialize_kafka=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(self.state.read_text())["/ecommerce/cloud-course/d/kafka/cluster-id"],
                         existing["/ecommerce/cloud-course/d/kafka/cluster-id"])
        self.assertFalse(self.generated.exists())

    def test_malformed_retained_kafka_id_is_not_replaced(self):
        existing = {
            "/ecommerce/cloud-course/d/kafka/cluster-id": "invalid\nretained-id",
            "/ecommerce/cloud-course/services/assistant-service/assistant.llm.api-key": "operator-provided-fixture",
        }
        self.state.write_text(json.dumps(existing))
        result = self.run_bootstrap()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("inspect retained metadata", result.stderr)
        self.assertEqual(json.loads(self.state.read_text()), existing)
        self.assertFalse(self.generated.exists())


if __name__ == "__main__":
    unittest.main()
