import base64
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import threading
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / "fargate-entrypoint.sh"
GUARD = (ROOT / "start-service.sh").read_text()
PAYMENT_KEYS = [
    "spring.datasource.username", "spring.datasource.password",
    "payment.order.credential", "payment.identity.service-token",
    "payment.internal.order-token", "payment.internal.finance-token",
    "payment.vnpay.tmn-code", "payment.vnpay.hash-secret",
]
CA_BUNDLE = Path("/etc/ssl/certs/ca-certificates.crt").read_bytes()
CERT_START = CA_BUNDLE.index(b"-----BEGIN CERTIFICATE-----")
CERT_END = CA_BUNDLE.index(b"-----END CERTIFICATE-----", CERT_START) + len(b"-----END CERTIFICATE-----")
PEM = CA_BUNDLE[CERT_START:CERT_END] + b"\n"


def secret_env_name(key):
    return "CONFIG_SECRET_" + key.upper().replace(".", "_").replace("-", "_")


class MetadataHandler(BaseHTTPRequestHandler):
    body = b"{}"

    def do_GET(self):
        if self.path != "/task":
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(type(self).body)

    def log_message(self, *_):
        pass


class FargateRuntimeTests(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), MetadataHandler)
        self.server_thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        MetadataHandler.body = json.dumps({"Containers": [{"Networks": [{"IPv4Addresses": ["10.42.2.50"]}]}]}).encode()
        self.server_thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server_thread.join)
        self.addCleanup(self.server.shutdown)
        temporary = tempfile.TemporaryDirectory(prefix="fargate-runtime-proof-")
        self.addCleanup(temporary.cleanup)
        self.runtime_root = Path(temporary.name) / "runtime"
        self.writer = Path(temporary.name) / "writer"
        self.base_env = {
            "PATH": os.environ["PATH"],
            "APP_RUNTIME": "spring",
            "APP_SERVICE": "payment-service",
            "APP_PORT": "8086",
            "ECS_CONTAINER_METADATA_URI_V4": f"http://127.0.0.1:{self.server.server_port}",
            "CONFIGTREE_MAPPING": json.dumps({key: secret_env_name(key) for key in PAYMENT_KEYS}),
            "RDS_CA_BUNDLE_BASE64": base64.b64encode(PEM).decode(),
        }
        for key in PAYMENT_KEYS:
            self.base_env[secret_env_name(key)] = "multi-line\nsecret-marker"

    def run_wrapper(self, env=None, command='printf runtime-ok'):
        wrapper = WRAPPER.read_text().replace("/tmp/ecommerce", str(self.runtime_root))
        command = command.replace("/tmp/ecommerce", str(self.runtime_root)).replace(
            "/tmp/fargate-runtime-writer", str(self.writer))
        runtime_env = self.base_env | (env or {})
        if "SIMULATOR_DB_URL" in runtime_env:
            runtime_env["SIMULATOR_DB_URL"] = runtime_env["SIMULATOR_DB_URL"].replace(
                "/tmp/ecommerce", str(self.runtime_root))
        return subprocess.run(
            ["bash", "-c", wrapper, "--", GUARD, "bash", "-c", command],
            env=runtime_env, text=True, capture_output=True, timeout=12,
        )

    def metadata(self, address="10.42.2.50"):
        MetadataHandler.body = json.dumps({"Containers": [{"Networks": [{"IPv4Addresses": [address]}]}]}).encode()

    def test_real_jq_metadata_and_ip_replacement_update_eureka_instance(self):
        self.metadata("10.42.2.50")
        result = self.run_wrapper(command='printf "%s\\n" "$SPRING_APPLICATION_JSON"')
        self.assertEqual(result.returncode, 0, result.stderr)
        instance = json.loads(result.stdout.strip())["eureka"]["instance"]
        self.assertEqual(instance["ip-address"], "10.42.2.50")
        self.assertEqual(instance["instance-id"], "payment-service:10.42.2.50:8086")
        self.metadata("10.42.1.70")
        result = self.run_wrapper(command='printf "%s\\n" "$SPRING_APPLICATION_JSON"')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout.strip())["eureka"]["instance"]["ip-address"], "10.42.1.70")
    def test_discovery_disables_eureka_client_without_database_inputs(self):
        result = self.run_wrapper({
            "APP_SERVICE": "discovery-service", "APP_PORT": "8761",
            "CONFIGTREE_MAPPING": "", "RDS_CA_BUNDLE_BASE64": "",
        }, command='printf "%s\\n" "$SPRING_APPLICATION_JSON"')
        self.assertEqual(result.returncode, 0, result.stderr)
        client = json.loads(result.stdout.strip())["eureka"]["client"]
        self.assertFalse(client["register-with-eureka"])
        self.assertFalse(client["fetch-registry"])

    def test_application_json_preserves_configuration_and_rejects_invalid_input(self):
        original = {"custom": {"value": 7}, "eureka": {"instance": {"metadata-map": {"rack": "fixture"}}}}
        result = self.run_wrapper({"SPRING_APPLICATION_JSON": json.dumps(original)},
                                  command='printf "%s" "$SPRING_APPLICATION_JSON"')
        self.assertEqual(result.returncode, 0, result.stderr)
        actual = json.loads(result.stdout)
        self.assertEqual(actual["custom"], original["custom"])
        self.assertEqual(actual["eureka"]["instance"]["metadata-map"], {"rack": "fixture"})
        self.assertEqual(actual["eureka"]["instance"]["ip-address"], "10.42.2.50")
        for invalid in ("{invalid-json", "[]", "null"):
            with self.subTest(invalid=invalid):
                result = self.run_wrapper({"SPRING_APPLICATION_JSON": invalid},
                                          command='printf forbidden > /tmp/fargate-runtime-writer')
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(self.writer.exists())
                self.assertIn("invalid Spring application JSON", result.stderr)

    def test_missing_malformed_and_nonprivate_metadata_fail_before_command(self):
        sentinel = 'printf forbidden > /tmp/fargate-runtime-writer'
        invalid_bodies = (
            b"not-json",
            json.dumps({"Containers": [{"Networks": [{"IPv4Addresses": ["8.8.8.8"]}]}]}).encode(),
            json.dumps({"Containers": [{"Networks": [{"IPv4Addresses": ["10.999.1.2"]}]}]}).encode(),
            json.dumps({"Containers": [{"Networks": [{"IPv4Addresses": ["10.42.2.50", "10.42.3.50"]}]}]}).encode(),
        )
        for body in invalid_bodies:
            MetadataHandler.body = body
            result = self.run_wrapper(command=sentinel)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.writer.exists())
        env = {"ECS_CONTAINER_METADATA_URI_V4": ""}
        result = self.run_wrapper(env, sentinel)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.writer.exists())

    def test_mapping_must_be_exact_and_secrets_must_be_nonblank(self):
        cases = [
            ({"CONFIGTREE_MAPPING": json.dumps({"../outside": "CONFIG_SECRET_OUTSIDE"})}, "canonical"),
            ({"CONFIGTREE_MAPPING": json.dumps({**{k: secret_env_name(k) for k in PAYMENT_KEYS}, "unexpected": "CONFIG_SECRET_UNEXPECTED"})}, "canonical"),
            ({secret_env_name(PAYMENT_KEYS[0]): " \t\n"}, PAYMENT_KEYS[0]),
        ]
        for overrides, message in cases:
            result = self.run_wrapper(overrides)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(message, result.stderr)

    def test_pem_secret_bytes_file_modes_and_secret_environment_unset(self):
        secret = "-----BEGIN PRIVATE KEY-----\nprivate-sentinel\n-----END PRIVATE KEY-----\n"
        env_name = secret_env_name("payment.vnpay.hash-secret")
        result = self.run_wrapper({env_name: secret}, command='printf "secret-env=%s\\n" "${CONFIG_SECRET_PAYMENT_VNPAY_HASH_SECRET-unset}"')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "secret-env=unset")
        self.assertNotIn("private-sentinel", result.stdout + result.stderr)
        path = self.runtime_root / "secrets/payment.vnpay.hash-secret"
        self.assertEqual(path.read_bytes(), secret.encode())
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        self.assertEqual((self.runtime_root / "secrets").stat().st_mode & 0o777, 0o700)
        self.assertEqual((self.runtime_root / "rds-ca-bundle.pem").read_bytes(), PEM)
        self.assertEqual((self.runtime_root / "rds-ca-bundle.pem").stat().st_mode & 0o777, 0o644)

    def test_assistant_requires_gemini_key_and_removes_it_from_process_environment(self):
        keys = ["spring.datasource.username", "spring.datasource.password",
                "assistant.internal.service-token", "assistant.llm.api-key"]
        env = {"APP_SERVICE": "assistant-service", "APP_PORT": "8088",
               "CONFIGTREE_MAPPING": json.dumps({key: secret_env_name(key) for key in keys}),
               "CONFIG_SECRET_ASSISTANT_INTERNAL_SERVICE_TOKEN": "smoke-only"}
        missing = self.run_wrapper(env)
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("assistant.llm.api-key", missing.stderr)
        env["CONFIG_SECRET_ASSISTANT_LLM_API_KEY"] = "private-sentinel"
        result = self.run_wrapper(env, 'printf "%s" "${CONFIG_SECRET_ASSISTANT_LLM_API_KEY-unset}"')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "unset")
        self.assertEqual((self.runtime_root / "secrets/assistant.llm.api-key").read_text(), "private-sentinel")

    def test_redis_requires_tls_and_keeps_password_in_product_configtree_only(self):
        keys = ["spring.datasource.username", "spring.datasource.password", "internal.security.service-token",
                "product.order.service-token", "product.notification.service-token", "product.internal.tokens.order",
                "product.internal.tokens.cart", "spring.data.redis.password"]
        env = {"APP_SERVICE": "product-service", "APP_PORT": "8087", "CACHE_REDIS_ENABLED": "true",
               "SPRING_DATA_REDIS_HOST": "cache.example.test", "SPRING_DATA_REDIS_USERNAME": "product-service",
               "CONFIGTREE_MAPPING": json.dumps({key: secret_env_name(key) for key in keys}),
               **{secret_env_name(key): "test-only" for key in keys}}
        self.assertIn("Redis TLS", self.run_wrapper(env).stderr)
        env["SPRING_DATA_REDIS_SSL_ENABLED"] = "true"
        self.assertIn("spring.data.redis.password", self.run_wrapper(env | {"CONFIG_SECRET_SPRING_DATA_REDIS_PASSWORD": ""}).stderr)
        result = self.run_wrapper(env, 'printf "%s" "${CONFIG_SECRET_SPRING_DATA_REDIS_PASSWORD-unset}"')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "unset")
        self.assertEqual((self.runtime_root / "secrets/spring.data.redis.password").read_text(), "test-only")

    def test_invalid_ca_stops_before_command(self):
        for value in ("not-base64!", base64.b64encode(b"not a certificate").decode()):
            result = self.run_wrapper({"RDS_CA_BUNDLE_BASE64": value}, 'printf forbidden > /tmp/fargate-runtime-writer')
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.writer.exists())

    def test_simulator_requires_four_secrets_tls_ca_and_https_urls(self):
        env = {
            "APP_RUNTIME": "simulator", "APP_SERVICE": "payment-service", "APP_PORT": "8089",
            "SIMULATOR_DB_URL": "jdbc:postgresql://db.example.test:5432/ecommerce?currentSchema=payment_simulator&sslmode=verify-full&sslrootcert=/tmp/ecommerce/rds-ca-bundle.pem",
            "SIMULATOR_DB_USERNAME": "simulator_app", "SIMULATOR_DB_PASSWORD": "separate-db-secret",
            "SIMULATOR_CREDENTIAL": "provider-key", "SIMULATOR_WEBHOOK_SECRET": "provider-hook",
            "SIMULATOR_PUBLIC_ORIGIN": "https://pay.example.test",
            "SIMULATOR_FRONTEND_RETURN_URL": "https://shop.example.test/checkout",
        }
        for key in ("SIMULATOR_DB_USERNAME", "SIMULATOR_DB_PASSWORD", "SIMULATOR_CREDENTIAL", "SIMULATOR_WEBHOOK_SECRET"):
            missing = env.copy()
            del missing[key]
            result = self.run_wrapper(missing, 'printf forbidden > /tmp/fargate-runtime-writer')
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.writer.exists())
            invalid = env | {key: " \n"}
            result = self.run_wrapper(invalid, 'printf forbidden > /tmp/fargate-runtime-writer')
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(self.writer.exists())
        for key, value in (("SIMULATOR_PUBLIC_ORIGIN", "http://pay.example.test"), ("SIMULATOR_FRONTEND_RETURN_URL", "https://*.example.test/checkout")):
            result = self.run_wrapper(env | {key: value}, 'printf forbidden > /tmp/fargate-runtime-writer')
            self.assertNotEqual(result.returncode, 0)
        result = self.run_wrapper(env)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_wrapper_preserves_application_exit_status(self):
        result = self.run_wrapper(command="exit 23")
        self.assertEqual(result.returncode, 23)


if __name__ == "__main__":
    unittest.main()
