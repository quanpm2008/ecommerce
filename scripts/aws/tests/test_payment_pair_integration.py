#!/usr/bin/env python3
"""Run a real payment-service + simulator pair with isolated PostgreSQL 16.

Build the two production images first, then run:
  PAYMENT_IMAGE=... SIMULATOR_IMAGE=... python3 scripts/aws/tests/test_payment_pair_integration.py

This local proof disables Eureka and Kafka only. It does not prove AWS/ECS,
Order-service, or full checkout integration. Requires Docker and openssl.
"""
from __future__ import annotations

import inspect
import importlib.util
import json
import os
import subprocess
import tempfile
import time
import unittest
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler
from pathlib import Path
PAYMENT_CONTAINER_WRAPPER = (
    Path(__file__).resolve().parents[3] / "infra/aws/fargate-entrypoint.sh"
).read_text()
START_SERVICE_GUARD = (
    Path(__file__).resolve().parents[3] / "infra/aws/start-service.sh"
).read_text()
PAYMENT_IMAGE = os.environ.get("PAYMENT_IMAGE")
SIMULATOR_IMAGE = os.environ.get("SIMULATOR_IMAGE")
POSTGRES_IMAGE = os.environ.get("POSTGRES_IMAGE", "postgres:16-alpine")
FIXTURE_IMAGE = os.environ.get("FIXTURE_IMAGE", "ecommerce-deployment-bootstrap:bootstrap-proof")
_bootstrap_spec = importlib.util.spec_from_file_location(
    "payment_pair_bootstrap", Path(__file__).resolve().parents[1] / "bootstrap-db.py")
_bootstrap = importlib.util.module_from_spec(_bootstrap_spec)
_bootstrap_spec.loader.exec_module(_bootstrap)
DB_PASSWORD = "pair-db-password-not-for-production"
PAYMENT_PASSWORD = "payment-db-password"
SIMULATOR_PASSWORD = "simulator-db-password"
PROVIDER_KEY = "pair-provider-key-not-for-production"
WEBHOOK_SECRET = "pair-webhook-secret-not-for-production"
ORDER_TOKEN = "pair-order-token-not-for-production"


def docker(*args: str, check: bool = True, timeout: int = 60, input: str | None = None) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(
        ["docker", *args], text=True, input=input, capture_output=True, check=False, timeout=timeout
    )
    if check and result.returncode != 0:
        raise RuntimeError(f"Docker command failed ({result.returncode}): {result.stderr.strip()}")
    return result


def http(url: str, *, method: str = "GET", body: bytes | None = None,
         headers: dict[str, str] | None = None, timeout: float = 8) -> tuple[int, bytes]:
    req = urllib.request.Request(url, data=body, headers=headers or {}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as response:
        with response:
            return response.code, response.read()


class LocalDependencies(BaseHTTPRequestHandler):
    customer_id = str(uuid.uuid4())
    order_id = str(uuid.uuid4())

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/metadata/task":
            payload = {"Containers": [{"Networks": [{"IPv4Addresses": ["10.42.1.50"]}]}]}
        elif self.path.startswith("/internal/v1/orders/checkout-sessions/") and self.path.endswith("/payable") and self.headers.get("X-Service-Token") == ORDER_TOKEN:
            payload = {"data": {
                "customerId": self.customer_id,
                "status": "AWAITING_PAYMENT",
                "expiresAt": (datetime.now(timezone.utc) + timedelta(minutes=15)).isoformat(),
                "totalAmountVnd": 150000,
                "orders": [{"orderId": self.order_id, "status": "AWAITING_PAYMENT"}],
            }}
        else:
            self.send_error(404)
            return
        raw = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, *_: object) -> None:
        pass


class PairProof(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        for command in (("docker", "info"), ("openssl", "version")):
            subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
        if not PAYMENT_IMAGE or not SIMULATOR_IMAGE:
            raise RuntimeError("Set PAYMENT_IMAGE and SIMULATOR_IMAGE to the built production images")
        for image in (PAYMENT_IMAGE, SIMULATOR_IMAGE, POSTGRES_IMAGE, FIXTURE_IMAGE):
            docker("image", "inspect", image)
        cls.suffix = uuid.uuid4().hex[:10]
        cls.network = f"payment-pair-{cls.suffix}"
        cls.pg = f"payment-pair-pg-{cls.suffix}"
        cls.payment = f"payment-pair-app-{cls.suffix}"
        cls.simulator = f"payment-pair-sim-{cls.suffix}"
        cls.dependency_container = f"payment-pair-dependencies-{cls.suffix}"
        cls.temp = tempfile.TemporaryDirectory(prefix="payment-pair-")
        cls.certs = Path(cls.temp.name)
        try:
            cls._create_certificates()
            cls._start_postgres()
            cls._start_dependencies()
            cls._create_roles()
            cls._start_payment()
            cls._wait_payment_ready()
            cls._start_simulator()
            cls._await(lambda: cls._inside("curl", "--connect-timeout", "3", "--max-time", "8", "-fsS",
                                           "http://127.0.0.1:8089/__sim/health").returncode == 0, "simulator health")
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        for name in (getattr(cls, "simulator", ""), getattr(cls, "payment", ""),
                     getattr(cls, "dependency_container", ""), getattr(cls, "pg", "")):
            if name:
                docker("rm", "-f", name, check=False)
        if getattr(cls, "network", None):
            docker("network", "rm", cls.network, check=False)
        if getattr(cls, "temp", None):
            cls.temp.cleanup()

    @classmethod
    def _create_certificates(cls) -> None:
        def run(*args: str) -> None:
            subprocess.run(["openssl", *args], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        ca_key, ca_cert = cls.certs / "ca.key", cls.certs / "ca.crt"
        server_key, csr, server_cert = cls.certs / "server.key", cls.certs / "server.csr", cls.certs / "server.crt"
        ext = cls.certs / "server.ext"
        ext.write_text("subjectAltName=DNS:db\nextendedKeyUsage=serverAuth\n")
        run("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(ca_key), "-out", str(ca_cert), "-subj", "/CN=pair-proof-ca", "-days", "2")
        run("req", "-newkey", "rsa:2048", "-nodes", "-keyout", str(server_key), "-out", str(csr), "-subj", "/CN=db")
        run("x509", "-req", "-in", str(csr), "-CA", str(ca_cert), "-CAkey", str(ca_key), "-CAcreateserial", "-out", str(server_cert), "-days", "2", "-extfile", str(ext))
        wrong_ca_key, wrong_ca_cert = cls.certs / "wrong-ca.key", cls.certs / "wrong-ca.crt"
        run("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(wrong_ca_key),
            "-out", str(wrong_ca_cert), "-subj", "/CN=untrusted-pair-proof-ca", "-days", "2")
        cls.wrong_ca_base64 = subprocess.check_output(["base64", "-w0", str(wrong_ca_cert)], text=True)
        server_key.chmod(0o600)
        cls.ca_base64 = subprocess.check_output(["base64", "-w0", str(ca_cert)], text=True)

    @classmethod
    def _start_postgres(cls) -> None:
        docker("network", "create", cls.network)
        docker("run", "-d", "--name", cls.pg, "--network", cls.network, "--network-alias", "db",
               "-e", f"POSTGRES_PASSWORD={DB_PASSWORD}",
               "-v", f"{cls.certs / 'server.crt'}:/tls/server.crt:ro",
               "-v", f"{cls.certs / 'server.key'}:/tls/server.key:ro",
               POSTGRES_IMAGE, "sh", "-c",
               "cp /tls/server.crt /tmp/server.crt && cp /tls/server.key /tmp/server.key "
               "&& chown postgres:postgres /tmp/server.crt /tmp/server.key "
               "&& chmod 600 /tmp/server.key "
               "&& exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/tmp/server.crt -c ssl_key_file=/tmp/server.key")
        cls._await(lambda: docker("exec", cls.pg, "pg_isready", "-U", "postgres", check=False).returncode == 0, "PostgreSQL readiness")

    @classmethod
    def _create_roles(cls) -> None:
        sql = f"""
        CREATE ROLE payment_app LOGIN PASSWORD '{PAYMENT_PASSWORD}';
        CREATE ROLE simulator_app LOGIN PASSWORD '{SIMULATOR_PASSWORD}';
        CREATE SCHEMA payment_service AUTHORIZATION payment_app;
        CREATE SCHEMA payment_simulator AUTHORIZATION simulator_app;
        """
        docker("exec", "-i", cls.pg, "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres", input=sql)

    @classmethod
    def _start_dependencies(cls) -> None:
        source = (
            "import json, uuid\n"
            "from datetime import datetime, timedelta, timezone\n"
            "from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer\n"
            f"ORDER_TOKEN = {ORDER_TOKEN!r}\n"
            + inspect.getsource(LocalDependencies)
            + "\nThreadingHTTPServer(('0.0.0.0', 8088), LocalDependencies).serve_forever()\n"
        )
        docker("run", "-d", "--name", cls.dependency_container, "--network", cls.network,
               "--network-alias", "pair-dependencies", "--entrypoint", "python3",
               FIXTURE_IMAGE, "-c", source)

    @classmethod
    def _metadata_url(cls) -> str:
        return "http://pair-dependencies:8088/metadata"

    @classmethod
    def _payment_env(cls) -> dict[str, str]:
        keys = {
            "spring.datasource.username": "payment_app",
            "spring.datasource.password": PAYMENT_PASSWORD,
            "payment.order.credential": ORDER_TOKEN,
            "payment.identity.service-token": "pair-identity-token",
            "payment.internal.order-token": ORDER_TOKEN,
            "payment.internal.finance-token": "pair-finance-token",
            "payment.provider.credential": PROVIDER_KEY,
            "payment.provider.webhook-secret": WEBHOOK_SECRET,
        }
        mapping = {key: "CONFIG_SECRET_" + key.upper().replace(".", "_").replace("-", "_") for key in keys}
        env = {
            "APP_RUNTIME": "spring", "APP_SERVICE": "payment-service", "APP_PORT": "8086",
            "CONFIGTREE_MAPPING": json.dumps(mapping, separators=(",", ":")),
            "ECS_CONTAINER_METADATA_URI_V4": cls._metadata_url(),
            "RDS_CA_BUNDLE_BASE64": cls.ca_base64,
            "SERVER_PORT": "8086",
            "SPRING_DATASOURCE_URL": "jdbc:postgresql://db:5432/postgres?currentSchema=payment_service&sslmode=verify-full&sslrootcert=/tmp/ecommerce/rds-ca-bundle.pem",
            "SPRING_FLYWAY_SCHEMAS": "payment_service", "SPRING_FLYWAY_DEFAULT_SCHEMA": "payment_service",
            "SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA": "payment_service",
            "SPRING_DATASOURCE_HIKARI_SCHEMA": "payment_service",
            "EUREKA_CLIENT_ENABLED": "false",
            "PAYMENT_ORDER_BASE_URL": "http://pair-dependencies:8088",
            "PAYMENT_PROVIDER_BASE_URL": "http://127.0.0.1:8089",
            "PAYMENT_PROVIDER_CREDENTIAL_HEADER": "X-Provider-Key",
            "PAYMENT_PROVIDER_ENVIRONMENT": "PAIR_PROOF",
        }
        env.update({"CONFIG_SECRET_" + key.upper().replace(".", "_").replace("-", "_"): value for key, value in keys.items()})
        return env

    @classmethod
    def _start_payment(cls) -> None:
        docker("exec", "-i", cls.pg, "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres",
               input=_bootstrap.migration_privilege_sql("grant", "payment_app"))
        env = cls._payment_env()
        command = ["run", "-d", "--name", cls.payment, "--network", cls.network,
                   "-p", "127.0.0.1::8086"]
        for key, value in env.items():
            command.extend(["-e", f"{key}={value}"])
        command.extend(["--entrypoint", "/bin/bash", PAYMENT_IMAGE, "-c",
                        PAYMENT_CONTAINER_WRAPPER, "--", START_SERVICE_GUARD,
                        "java", "-jar", "/app/app.jar"])
        docker(*command)
        cls.payment_port = int(docker("port", cls.payment, "8086/tcp").stdout.strip().rsplit(":", 1)[1])

    @classmethod
    def _sim_env(cls, *, password: str = SIMULATOR_PASSWORD, ca: str | None = None) -> dict[str, str]:
        return {
            "APP_RUNTIME": "simulator", "APP_SERVICE": "payment-service",
            "SIMULATOR_PORT": "8089", "SIMULATOR_DB_URL": "jdbc:postgresql://db:5432/postgres?currentSchema=payment_simulator&sslmode=verify-full&sslrootcert=/tmp/ecommerce/rds-ca-bundle.pem",
            "SIMULATOR_DB_USERNAME": "simulator_app", "SIMULATOR_DB_PASSWORD": password,
            "SIMULATOR_DB_SCHEMA": "payment_simulator", "SIMULATOR_DB_POOL_SIZE": "5",
            "SIMULATOR_CREDENTIAL": PROVIDER_KEY, "SIMULATOR_CREDENTIAL_HEADER": "X-Provider-Key",
            "SIMULATOR_WEBHOOK_SECRET": WEBHOOK_SECRET,
            "REQUIRED_ENV_KEYS": "SIMULATOR_DB_URL SIMULATOR_DB_SCHEMA SIMULATOR_DB_POOL_SIZE SIMULATOR_PORT",
            "REQUIRED_HTTPS_ENV_KEYS": "SIMULATOR_PUBLIC_ORIGIN SIMULATOR_FRONTEND_RETURN_URL",
            "SIMULATOR_WEBHOOK_URL": "http://127.0.0.1:8086/api/v1/payments/webhooks/demo-provider",
            "SIMULATOR_PUBLIC_ORIGIN": "https://pay.example.test",
            "SIMULATOR_FRONTEND_RETURN_URL": "https://frontend.example.test/checkout",
            "RDS_CA_BUNDLE_BASE64": ca if ca is not None else cls.ca_base64,
        }

    @classmethod
    def _start_simulator(cls, *, password: str = SIMULATOR_PASSWORD, ca: str | None = None) -> None:
        command = ["run", "-d", "--name", cls.simulator, "--network", f"container:{cls.payment}"]
        for key, value in cls._sim_env(password=password, ca=ca).items():
            command.extend(["-e", f"{key}={value}"])
        command.extend(["--entrypoint", "/bin/bash", SIMULATOR_IMAGE, "-c",
                        PAYMENT_CONTAINER_WRAPPER, "--", START_SERVICE_GUARD,
                        "java", "-jar", "/app/app.jar"])
        docker(*command)

    @classmethod
    def _wait_payment_ready(cls, seconds: int = 150) -> None:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            state = docker("inspect", "-f", "{{.State.Running}}", cls.payment, check=False).stdout.strip()
            if state != "true":
                info = docker("inspect", "-f", "{{json .State}} {{.Path}} {{json .Args}}", cls.payment, check=False).stdout.strip()
                logs = docker("logs", "--tail", "150", cls.payment, check=False)
                raise AssertionError(f"payment container exited before readiness: {info}\n{logs.stdout}{logs.stderr}")
            if cls._inside("curl", "--connect-timeout", "3", "--max-time", "8", "-fsS",
                           "http://127.0.0.1:8086/actuator/health").returncode == 0:
                docker("exec", "-i", cls.pg, "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "postgres",
                       input=_bootstrap.migration_privilege_sql("revoke", "payment_app"))
                return
            time.sleep(1)
        logs = docker("logs", "--tail", "150", cls.payment, check=False)
        raise AssertionError(f"timed out waiting for payment health\n{logs.stdout}{logs.stderr}")

    @classmethod
    def _restart_pair(cls) -> None:
        docker("rm", "-f", cls.simulator, cls.payment)
        cls._start_payment()
        cls._wait_payment_ready()
        cls._start_simulator()
        cls._await(lambda: cls._inside("curl", "--connect-timeout", "3", "--max-time", "8", "-fsS",
                                       "http://127.0.0.1:8089/__sim/health").returncode == 0, "restarted simulator health")

    @classmethod
    def _inside(cls, *args: str, check: bool = False) -> subprocess.CompletedProcess[str]:
        return docker("exec", cls.payment, *args, check=check)

    @classmethod
    def _await(cls, predicate: object, what: str, seconds: int = 150) -> None:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            try:
                if predicate():  # type: ignore[operator]
                    return
            except Exception:
                pass
            time.sleep(1)
        logs = ""
        for name in (getattr(cls, "payment", ""), getattr(cls, "simulator", "")):
            if name:
                logs += docker("logs", "--tail", "100", name, check=False).stdout
        raise AssertionError(f"Timed out waiting for {what}\n{logs}")

    @classmethod
    def _sql(cls, statement: str, *, user: str = "postgres") -> str:
        result = docker("exec", cls.pg, "psql", "-At", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", "postgres", "-c", statement)
        return result.stdout.strip()

    def _inside_http(self, url: str, *, method: str = "GET", body: str | None = None,
                     headers: dict[str, str] | None = None) -> tuple[int, bytes]:
        args = ["curl", "--connect-timeout", "3", "--max-time", "8", "-sS", "-o", "/tmp/pair-response", "-w", "%{http_code}", "-X", method]
        for key, value in (headers or {}).items():
            args.extend(["-H", f"{key}: {value}"])
        if body is not None:
            args.extend(["-H", "Content-Type: application/json", "--data-binary", body])
        args.append(url)
        result = self._inside(*args, check=True)
        return int(result.stdout), self._inside("cat", "/tmp/pair-response", check=True).stdout.encode()

    def test_provider_create_confirm_webhook_and_durable_state(self) -> None:
        checkout_id = str(uuid.uuid4())
        self.assertEqual("f", self._sql("SELECT has_database_privilege('payment_app',current_database(),'CREATE');"))
        self.assertEqual("f", self._sql("SELECT has_database_privilege('simulator_app',current_database(),'CREATE');"))
        url = f"http://127.0.0.1:{self.payment_port}/internal/v1/payments/checkouts/{checkout_id}/provider-session"
        status, _ = http(url, method="POST", body=b"", headers={"X-Service-Token": "wrong"})
        self.assertEqual(401, status)
        status, raw = http(url, method="POST", body=b"", headers={"X-Service-Token": ORDER_TOKEN})
        self.assertEqual(200, status, raw)
        collection = json.loads(raw)["data"]
        self.assertEqual("PENDING", collection["status"])
        payment_id = collection["paymentId"]
        payment_url = collection["paymentUrl"]
        self.assertTrue(payment_url.startswith("https://pay.example.test/pay/"))
        token = payment_url.rsplit("/", 1)[1]
        status, queried = self._inside_http(f"http://127.0.0.1:8089/v1/payments/{payment_id}",
                                            headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(200, status)
        self.assertEqual("PENDING", json.loads(queried)["status"])
        self.assertEqual(payment_url, json.loads(queried)["paymentUrl"])

        status, page = self._inside_http(f"http://127.0.0.1:8089/pay/{token}")
        self.assertEqual(200, status)
        self.assertIn(b"150,000 VND", page)
        status, _ = self._inside_http(f"http://127.0.0.1:8089/pay/{token}/confirm",
                                      method="POST", body='{\"status\":\"SUCCESS\"}')
        self.assertEqual(200, status)
        self._await(lambda: self._sql(f"SELECT status FROM payment_service.payments WHERE payment_id = '{payment_id}'") == "SUCCESS",
                    "payment-service to accept the simulator's signed webhook")
        self.assertEqual("SUCCESS", self._sql(f"SELECT status FROM payment_service.payments WHERE payment_id = '{payment_id}'"))
        self.assertEqual("SUCCESS", self._sql(f"SELECT status FROM payment_simulator.sim_payments WHERE payment_id = '{payment_id}'"))
        self.assertEqual(token, self._sql(f"SELECT token FROM payment_simulator.sim_payments WHERE payment_id = '{payment_id}'"))
        callback_receipt = self._sql(
            "SELECT count(*) FROM payment_service.provider_webhook_inbox "
            "WHERE event_id = (SELECT last_event_id::text FROM payment_simulator.sim_payments "
            f"WHERE payment_id = '{payment_id}')"
        )
        self.assertEqual("1", callback_receipt, "payment service must accept and record the real signed callback")

        refund_id, refund_attempt = str(uuid.uuid4()), str(uuid.uuid4())
        status, refund = self._inside_http("http://127.0.0.1:8089/v1/refunds", method="POST",
                                           body=json.dumps({
                                               "refundId": refund_id, "attemptId": refund_attempt,
                                               "paymentId": payment_id, "providerTransactionId":
                                               self._sql(f"SELECT provider_transaction_id FROM payment_simulator.sim_payments WHERE payment_id = '{payment_id}'"),
                                               "amountVnd": 50000, "currency": "VND",
                                           }), headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(200, status)
        self.assertEqual("SUCCESS", json.loads(refund)["status"])
        self.assertEqual("SUCCESS", self._sql(f"SELECT status FROM payment_simulator.sim_refund_attempts WHERE refund_id = '{refund_id}' AND attempt_id = '{refund_attempt}'"))
        missing_refund, missing_attempt = str(uuid.uuid4()), str(uuid.uuid4())
        status, absence = self._inside_http(
            f"http://127.0.0.1:8089/v1/refunds/{missing_refund}/attempts/{missing_attempt}",
            headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(404, status)
        tombstone_id = json.loads(absence)["providerRefundId"]
        self.assertTrue(tombstone_id)
        self.assertEqual("1", self._sql(f"SELECT count(*) FROM payment_simulator.sim_closed_missing_attempts WHERE refund_id = '{missing_refund}' AND attempt_id = '{missing_attempt}'"))
        env = docker("inspect", "-f", "{{json .Config.Env}}", self.simulator).stdout
        self.assertIn('"SIMULATOR_DB_POOL_SIZE=5"', env)
        active = int(self._sql("SELECT count(*) FROM pg_stat_activity WHERE usename = 'simulator_app'"))
        self.assertLessEqual(active, 5, "simulator connections must remain within its configured pool bound")

        type(self)._restart_pair()
        self.assertEqual("SUCCESS", self._sql(f"SELECT status FROM payment_service.payments WHERE payment_id = '{payment_id}'"))
        status, raw = self._inside_http(f"http://127.0.0.1:8089/v1/payments/{payment_id}",
                                        headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(200, status)
        self.assertEqual("SUCCESS", json.loads(raw)["status"])
        self.assertIsNone(json.loads(raw)["paymentUrl"])
        status, raw = self._inside_http(f"http://127.0.0.1:8089/v1/refunds/{refund_id}/attempts/{refund_attempt}",
                                        headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(200, status)
        self.assertEqual("SUCCESS", json.loads(raw)["status"])
        status, raw = self._inside_http(f"http://127.0.0.1:8089/v1/refunds/{missing_refund}/attempts/{missing_attempt}",
                                        headers={"X-Provider-Key": PROVIDER_KEY})
        self.assertEqual(404, status)
        self.assertEqual(tombstone_id, json.loads(raw)["providerRefundId"])
        self.assertEqual(token, self._sql(f"SELECT token FROM payment_simulator.sim_payments WHERE payment_id = '{payment_id}'"))

    def test_wrong_database_credentials_and_ca_fail_without_fallback(self) -> None:
        for label, password, ca, diagnostic in (
            ("credentials", "incorrect-password", None, "password authentication failed"),
            ("certificate", SIMULATOR_PASSWORD, self.wrong_ca_base64, "pkix path building failed"),
        ):
            docker("stop", self.simulator)
            name = f"payment-pair-reject-{label}-{self.suffix}"
            env = self._sim_env(password=password, ca=ca)
            command = ["run", "-d", "--name", name, "--network", f"container:{self.payment}"]
            for key, value in env.items():
                command.extend(["-e", f"{key}={value}"])
            command.extend(["--entrypoint", "/bin/bash", SIMULATOR_IMAGE, "-c",
                            PAYMENT_CONTAINER_WRAPPER, "--", START_SERVICE_GUARD,
                            "java", "-jar", "/app/app.jar"])
            try:
                docker(*command)
                exit_code = docker("wait", name, timeout=30).stdout.strip()
                self.assertNotEqual("0", exit_code, f"{label} should reject startup")
                log_result = docker("logs", name, check=False)
                logs = log_result.stdout + log_result.stderr
                state = docker("inspect", "-f", "{{.State.Running}}", name).stdout.strip()
                self.assertEqual("false", state, f"{label} must stop after rejecting its database prerequisite")
                self.assertIn(diagnostic, logs.lower(), f"{label} must fail for the expected database prerequisite")
                self.assertNotIn("started on port", logs.lower())
            finally:
                docker("rm", "-f", name, check=False)
                docker("start", self.simulator)
                type(self)._await(lambda: self._inside("curl", "--connect-timeout", "3", "--max-time", "8", "-fsS",
                                                       "http://127.0.0.1:8089/__sim/health").returncode == 0,
                                  "restored simulator after startup negative case")

    def test_database_outage_is_not_hidden_by_simulator_health(self) -> None:
        docker("stop", self.pg)
        try:
            status, _ = self._inside_http("http://127.0.0.1:8089/__sim/health")
            self.assertEqual(200, status, "current liveness endpoint does not prove database readiness")
            payload = json.dumps({
                "paymentId": str(uuid.uuid4()), "checkoutSessionId": str(uuid.uuid4()),
                "amountVnd": 1000, "currency": "VND",
                "expiresAt": (datetime.now(timezone.utc) + timedelta(minutes=5)).isoformat(),
            })
            probe = self._inside(
                "curl", "--connect-timeout", "2", "--max-time", "3", "--fail", "-sS",
                "-H", f"X-Provider-Key: {PROVIDER_KEY}", "-H", "Content-Type: application/json",
                "--data-binary", payload, "http://127.0.0.1:8089/v1/payments",
            )
            self.assertIn(probe.returncode, (22, 28, 52),
                          "provider gate must reject HTTP errors, timeout or connection closure during DB outage")
        finally:
            docker("start", self.pg)
            type(self)._await(lambda: docker("exec", self.pg, "pg_isready", "-U", "postgres", check=False).returncode == 0, "PostgreSQL recovery")



if __name__ == "__main__":
    unittest.main(verbosity=2)
