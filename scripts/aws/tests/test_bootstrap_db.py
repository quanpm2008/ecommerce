import base64
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import uuid


ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "scripts/aws/bootstrap-db.py"
ROLE_SCHEMAS = {
    "identity_app": "identity", "product_app": "public", "cart_app": "cart", "order_app": "orders",
    "payment_app": "payment_service", "finance_app": "finance", "notification_app": "notification",
    "simulator_app": "payment_simulator",
    "assistant_app": "assistant",
}


FAKE_AWS = r'''#!/usr/bin/env python3
import json, os, sys
args = sys.argv[1:]
if args[:2] == ["secretsmanager", "get-secret-value"]:
    print(json.dumps({"SecretString": json.dumps({"username": os.environ.get("TEST_MASTER_USER", "postgres"), "password": os.environ["TEST_MASTER_PASSWORD"]})}))
elif args[:2] == ["ssm", "get-parameters"]:
    values = json.loads(os.environ["TEST_DB_PASSWORDS"])
    names = args[args.index("--names") + 1:args.index("--output")]
    print(json.dumps({"Parameters": [{"ARN": name, "Value": values[name]} for name in names], "InvalidParameters": []}))
else:
    raise SystemExit(2)
'''


PSQL_WRAPPER = r'''#!/bin/sh
exec docker run --rm -i --network "$PGTEST_NETWORK" \
  -v "$PGSSLROOTCERT:/tmp/bootstrap-ca.pem:ro" \
  -e PGHOST=pg-bootstrap-test -e PGPORT=5432 -e PGDATABASE -e PGUSER -e PGPASSWORD \
  -e PGSSLMODE=verify-full -e PGSSLROOTCERT=/tmp/bootstrap-ca.pem -e PGCONNECT_TIMEOUT=5 \
  postgres:16-alpine psql --no-psqlrc "$@"
'''


@unittest.skipUnless(shutil.which("docker"), "Docker is required for PostgreSQL 16 integration")
class BootstrapDatabaseIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.suffix = uuid.uuid4().hex[:10]
        cls.network = "bootstrap-db-" + cls.suffix
        cls.container = "bootstrap-pg-" + cls.suffix
        cls.temp = tempfile.TemporaryDirectory(prefix="bootstrap-db-test-")
        cls.directory = Path(cls.temp.name)
        cls.bin = cls.directory / "bin"
        cls.bin.mkdir()
        cls.aws = cls.bin / "aws"
        cls.aws.write_text(FAKE_AWS)
        cls.aws.chmod(0o700)
        cls.psql = cls.bin / "psql"
        cls.psql.write_text(PSQL_WRAPPER)
        cls.psql.chmod(0o700)
        cls.cert = cls.directory / "server.crt"
        cls.key = cls.directory / "server.key"
        generated = subprocess.run([
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
            "-keyout", str(cls.key), "-out", str(cls.cert), "-subj", "/CN=pg-bootstrap-test",
            "-addext", "subjectAltName=DNS:pg-bootstrap-test",
        ], capture_output=True, text=True)
        if generated.returncode:
            raise unittest.SkipTest("OpenSSL is required to create the disposable PostgreSQL TLS certificate")
        cls.key.chmod(0o600)
        subprocess.run(["docker", "network", "create", cls.network], check=True, capture_output=True)
        start = subprocess.run([
            "docker", "run", "-d", "--name", cls.container, "--network", cls.network,
            "--network-alias", "pg-bootstrap-test", "-e", "POSTGRES_PASSWORD=fixture-master-password",
            "-v", f"{cls.cert}:/fixture/server.crt:ro", "-v", f"{cls.key}:/fixture/server.key:ro",
            "postgres:16-alpine", "sh", "-c",
            "cp /fixture/server.crt /tmp/server.crt && cp /fixture/server.key /tmp/server.key && "
            "chown postgres:postgres /tmp/server.crt /tmp/server.key && chmod 0600 /tmp/server.key && "
            "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/tmp/server.crt -c ssl_key_file=/tmp/server.key",
        ], capture_output=True, text=True)
        if start.returncode:
            subprocess.run(["docker", "network", "rm", cls.network], capture_output=True)
            raise unittest.SkipTest("Unable to start disposable PostgreSQL 16 container")
        for _ in range(50):
            logs = subprocess.run(["docker", "logs", cls.container], capture_output=True, text=True).stdout
            ready = subprocess.run(["docker", "exec", cls.container, "pg_isready", "-U", "postgres"], capture_output=True)
            if "PostgreSQL init process complete" in logs and ready.returncode == 0:
                break
            time.sleep(0.2)
        else:
            raise unittest.SkipTest("Disposable PostgreSQL container did not become ready")
        created_database = subprocess.run(
            ["docker", "exec", cls.container, "psql", "-U", "postgres", "-d", "postgres", "-c", "CREATE DATABASE ecommerce;"],
            capture_output=True, text=True)
        if created_database.returncode:
            raise unittest.SkipTest("Unable to create disposable test database: " + created_database.stderr.strip())
        cls.env = os.environ.copy()
        cls.env.update({
            "PATH": str(cls.bin) + os.pathsep + cls.env.get("PATH", ""),
            "PGTEST_NETWORK": cls.network,
            "PGSSLROOTCERT": str(cls.cert),
            "DB_PASSWORD_PARAMETER_ARNS": json.dumps({role: f"arn:aws:ssm:ap-southeast-1:123456789012:parameter/{role}" for role in ROLE_SCHEMAS}),
            "MASTER_SECRET_ARN": "arn:aws:secretsmanager:ap-southeast-1:123456789012:secret:fixture",
            "RDS_HOST": "pg-bootstrap-test",
            "RDS_CA_BUNDLE_BASE64": base64.b64encode(cls.cert.read_bytes()).decode("ascii"),
            "TEST_MASTER_PASSWORD": "fixture-master-password",
            "TEST_DB_PASSWORDS": json.dumps({f"arn:aws:ssm:ap-southeast-1:123456789012:parameter/{role}": f"password-{role}-fixture" for role in ROLE_SCHEMAS}),
            "AWS_REGION": "ap-southeast-1",
        })
        cls.admin_env = cls.env.copy()
        cls.admin_env.update({"PGHOST": "pg-bootstrap-test", "PGPORT": "5432", "PGDATABASE": "ecommerce",
                              "PGUSER": "postgres", "PGPASSWORD": "fixture-master-password", "PGSSLMODE": "verify-full"})
        cls.application_passwords = {role: f"password-{role}-fixture" for role in ROLE_SCHEMAS}

    @classmethod
    def tearDownClass(cls):
        if hasattr(cls, "container"):
            subprocess.run(["docker", "rm", "-f", cls.container], capture_output=True)
            subprocess.run(["docker", "network", "rm", cls.network], capture_output=True)
        if hasattr(cls, "temp"):
            cls.temp.cleanup()

    def run_bootstrap(self, database="ecommerce", action="bootstrap", role=""):
        env = self.env.copy()
        env["DATABASE_NAME"] = database
        env["BOOTSTRAP_ACTION"] = action
        env["MIGRATION_ROLE"] = role
        return subprocess.run([sys.executable, str(SCRIPT)], env=env, capture_output=True, text=True, timeout=120)

    def run_psql(self, sql, username="postgres", password="fixture-master-password", database="ecommerce"):
        env = self.env.copy()
        env.update({"PGDATABASE": database, "PGUSER": username, "PGPASSWORD": password,
                    "PGSSLMODE": "verify-full", "PGSSLROOTCERT": str(self.cert)})
        return subprocess.run(["psql", "--set", "ON_ERROR_STOP=1", "--tuples-only", "--no-align"],
                              input=sql, env=env, capture_output=True, text=True, timeout=60)

    def test_nonsuperuser_master_provisions_and_reuses_schemas_without_retaining_set_role(self):
        master = "rds_master_fixture"
        database = "rds_bootstrap_fixture"
        created = self.run_psql(
            f"CREATE ROLE {master} LOGIN CREATEROLE CREATEDB PASSWORD 'fixture-master-password';",
            database="postgres")
        self.assertEqual(created.returncode, 0, created.stderr)
        created = self.run_psql(f"CREATE DATABASE {database} OWNER {master};", database="postgres")
        self.assertEqual(created.returncode, 0, created.stderr)
        env = dict(self.env, DATABASE_NAME=database, TEST_MASTER_USER=master)
        for _ in range(2):
            result = subprocess.run([sys.executable, str(SCRIPT)], env=env, capture_output=True, text=True, timeout=120)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(json.loads(result.stdout)["status"], "ready")
        migrations = ROOT / "assistant-service/src/main/resources/db/migration"
        sql = "\n".join(path.read_text() for path in sorted(migrations.glob("V*.sql")))
        migrated = self.run_psql("SET search_path TO assistant;\n" + sql +
                                 "\nSELECT has_database_privilege(current_database(), 'CREATE'), count(*) FROM chat_turns;",
                                 "assistant_app", self.application_passwords["assistant_app"], database)
        self.assertEqual(migrated.returncode, 0, migrated.stderr)
        self.assertEqual(migrated.stdout.strip().splitlines()[-1], "f|0")
        denied = self.run_psql("SELECT * FROM assistant.chat_turns;", "cart_app",
                               self.application_passwords["cart_app"], database)
        self.assertIn("permission denied", denied.stderr)
        permissions = self.run_psql(
            "SELECT rolname FROM pg_roles WHERE rolname IN (" +
            ",".join("'" + role + "'" for role in ROLE_SCHEMAS) +
            f") AND pg_has_role('{master}',oid,'SET');", database=database)
        self.assertEqual(permissions.returncode, 0, permissions.stderr)
        self.assertEqual(permissions.stdout.strip(), "")
    def run_product_migrations_and_validation(self):
        container = "product-hibernate-" + self.suffix
        jdbc = ("jdbc:postgresql://pg-bootstrap-test:5432/ecommerce?currentSchema=public"
                "&sslmode=verify-full&sslrootcert=/tmp/bootstrap-ca.pem&options=-c%20TimeZone%3DUTC")
        args = [
            "docker", "run", "-d", "--name", container, "--network", self.network,
            "-v", f"{self.cert}:/tmp/bootstrap-ca.pem:ro",
            "-e", f"SPRING_DATASOURCE_URL={jdbc}",
            "-e", "SPRING_DATASOURCE_USERNAME=product_app",
            "-e", f"SPRING_DATASOURCE_PASSWORD={self.application_passwords['product_app']}",
            "-e", "SPRING_FLYWAY_ENABLED=true",
            "-e", "SPRING_FLYWAY_SCHEMAS=public",
            "-e", "SPRING_FLYWAY_DEFAULT_SCHEMA=public",
            "-e", "SPRING_FLYWAY_TABLE=product_schema_history",
            "-e", "SPRING_FLYWAY_BASELINE_ON_MIGRATE=true",
            "-e", "SPRING_FLYWAY_BASELINE_VERSION=0",
            "-e", "SPRING_JPA_HIBERNATE_DDL_AUTO=validate",
            "-e", "SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA=public",
            "-e", "SPRING_DATASOURCE_HIKARI_SCHEMA=public",
            "-e", "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=5",
            "-e", "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=1",
            "-e", "EUREKA_CLIENT_ENABLED=false",
            "-e", "SPRING_JPA_SHOW_SQL=false",
            "-e", "PRODUCT_SEED_ENABLED=false",
            "-e", "PRODUCT_MEDIA_AWS_MODE=false",
            "-e", "SERVER_PORT=0",
            os.environ.get("PRODUCT_IMAGE", "ecommerce/product-service:fargate-runtime-proof"),
        ]
        started = subprocess.run(args, capture_output=True, text=True)
        self.assertEqual(started.returncode, 0, started.stderr)
        try:
            for _ in range(240):
                logs = subprocess.run(["docker", "logs", container], capture_output=True, text=True).stdout
                if "Started ProductServiceApplication" in logs:
                    return
                state = subprocess.run(
                    ["docker", "inspect", "--format", "{{.State.Status}}", container],
                    capture_output=True, text=True).stdout.strip()
                if state != "running":
                    self.fail("Product Hibernate validation startup failed:\n" + logs[-6000:])
                time.sleep(0.5)
            self.fail("Product Hibernate validation did not complete:\n" + logs[-6000:])
        finally:
            subprocess.run(["docker", "rm", "-f", container], capture_output=True)

    def test_role_isolation_product_migrations_reuse_and_partial_abort(self):
        first = self.run_bootstrap()
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(json.loads(first.stdout), {"database": "ecommerce", "schemas": list(ROLE_SCHEMAS.values()), "status": "ready"})
        for role, schema in ROLE_SCHEMAS.items():
            result = self.run_psql(f"SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname='{schema}';")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), role)

        self.assertEqual(self.run_psql("CREATE TABLE payment_service.private_fixture (id integer); INSERT INTO payment_service.private_fixture VALUES (7);", "payment_app", self.application_passwords["payment_app"]).returncode, 0)
        denied = self.run_psql("SELECT * FROM payment_service.private_fixture;", "simulator_app", self.application_passwords["simulator_app"])
        self.assertNotEqual(denied.returncode, 0)
        self.assertIn("permission denied", denied.stderr)
        simulator_schema = self.run_psql("SET search_path TO payment_simulator; CREATE TABLE sim_restart_fixture (id integer primary key, token text not null, tombstone boolean not null); INSERT INTO sim_restart_fixture VALUES (1, 'stable-token', true);", "simulator_app", self.application_passwords["simulator_app"])
        self.assertEqual(simulator_schema.returncode, 0, simulator_schema.stderr)
        persisted_simulator = self.run_psql("SET search_path TO payment_simulator; SELECT token || ':' || tombstone FROM sim_restart_fixture WHERE id=1;", "simulator_app", self.application_passwords["simulator_app"])
        self.assertEqual(persisted_simulator.stdout.strip().splitlines()[-1], "stable-token:true")

        self.run_product_migrations_and_validation()
        history = self.run_psql(
            "SELECT string_agg(version,',' ORDER BY installed_rank) FROM public.product_schema_history WHERE type='SQL' AND success;",
            "product_app", self.application_passwords["product_app"])
        self.assertEqual(history.returncode, 0, history.stderr)
        self.assertEqual(history.stdout.strip(), "1,2,3,4,5,6")
        categories = self.run_psql("SELECT count(*) FROM categories;", "product_app", self.application_passwords["product_app"])
        self.assertEqual(categories.returncode, 0, categories.stderr)
        self.assertEqual(categories.stdout.strip(), "10")
        product_id = "44444444-4444-4444-4444-444444444444"
        self.assertEqual(self.run_psql(
            "INSERT INTO products (product_id,seller_id,category_id,product_name,price_vnd,status,media,created_at,updated_at,normalized_name) "
            f"VALUES ('{product_id}','55555555-5555-5555-5555-555555555555','c1111111-1111-1111-1111-111111111111','Phone',1,'SELLING','[]',now(),now(),'phone');",
            "product_app", self.application_passwords["product_app"]).returncode, 0)
        second = self.run_bootstrap()
        self.assertEqual(second.returncode, 0, second.stderr)
        row = self.run_psql(f"SELECT product_name FROM products WHERE product_id='{product_id}';", "product_app", self.application_passwords["product_app"])
        self.assertEqual(row.stdout.strip(), "Phone")
        sim_row = self.run_psql("SET search_path TO payment_simulator; SELECT token || ':' || tombstone FROM sim_restart_fixture WHERE id=1;", "simulator_app", self.application_passwords["simulator_app"])
        self.assertEqual(sim_row.stdout.strip().splitlines()[-1], "stable-token:true")

        self.assertEqual(self.run_psql("CREATE DATABASE bootstrap_partial;" ).returncode, 0)
        self.assertEqual(self.run_psql("CREATE TABLE categories (id integer);", database="bootstrap_partial").returncode, 0)
        partial = self.run_bootstrap("bootstrap_partial")
        self.assertNotEqual(partial.returncode, 0)
        self.assertNotIn("CREATE TABLE products", partial.stderr)
        untouched = self.run_psql("SELECT count(*) FROM information_schema.tables WHERE table_schema='public';", database="bootstrap_partial")
        self.assertEqual(untouched.stdout.strip(), "1")
        self.assertEqual(self.run_psql("CREATE DATABASE bootstrap_wrong_shape;").returncode, 0)
        self.assertEqual(self.run_psql("ALTER SCHEMA public OWNER TO product_app;", database="bootstrap_wrong_shape").returncode, 0)
        wrong_shape = self.run_psql(
            "CREATE TABLE categories (wrong_column integer); CREATE TABLE products (wrong_column integer); "
            "CREATE TABLE reviews (wrong_column integer);",
            "product_app", self.application_passwords["product_app"], "bootstrap_wrong_shape")
        self.assertEqual(wrong_shape.returncode, 0, wrong_shape.stderr)
        before = self.run_psql(
            "SELECT string_agg(table_name || ':' || column_name, ',' ORDER BY table_name,column_name) "
            "FROM information_schema.columns WHERE table_schema='public';", database="bootstrap_wrong_shape")
        wrong = self.run_bootstrap("bootstrap_wrong_shape")
        self.assertNotEqual(wrong.returncode, 0)
        self.assertIn("Product base table shape mismatch", wrong.stderr)
        after = self.run_psql(
            "SELECT string_agg(table_name || ':' || column_name, ',' ORDER BY table_name,column_name) "
            "FROM information_schema.columns WHERE table_schema='public';", database="bootstrap_wrong_shape")
        self.assertEqual(after.stdout, before.stdout)

    def test_temporary_create_is_verified_revoked_and_never_granted_to_simulator(self):
        database = "bootstrap_permissions"
        created = self.run_psql(f"CREATE DATABASE {database};")
        self.assertEqual(created.returncode, 0, created.stderr)
        ready = self.run_bootstrap(database)
        self.assertEqual(ready.returncode, 0, ready.stderr)
        for role, schema in ROLE_SCHEMAS.items():
            if role == "simulator_app":
                continue
            with self.subTest(role=role):
                grant = self.run_bootstrap(database, "grant", role)
                self.assertEqual(grant.returncode, 0, grant.stderr)
                self.assertTrue(json.loads(grant.stdout)["create"])
                initialization = self.run_psql(
                    f"CREATE SCHEMA IF NOT EXISTS {schema};", role,
                    self.application_passwords[role], database)
                self.assertEqual(initialization.returncode, 0, initialization.stderr)
                duplicate = self.run_bootstrap(database, "grant", role)
                self.assertNotEqual(duplicate.returncode, 0)
                for _ in range(2):
                    revoked = self.run_bootstrap(database, "revoke", role)
                    self.assertEqual(revoked.returncode, 0, revoked.stderr)
                    self.assertFalse(json.loads(revoked.stdout)["create"])
                forbidden = self.run_psql(
                    f"CREATE SCHEMA IF NOT EXISTS {schema};", role,
                    self.application_passwords[role], database)
                self.assertNotEqual(forbidden.returncode, 0)
                self.assertIn("permission denied", forbidden.stderr)
                own_tables = self.run_psql(
                    f"CREATE TABLE {schema}.permission_fixture (id integer);",
                    role, self.application_passwords[role], database)
                self.assertEqual(own_tables.returncode, 0, own_tables.stderr)
        denied = self.run_bootstrap(database, "grant", "simulator_app")
        self.assertNotEqual(denied.returncode, 0)
        self.assertIn("invalid migration privilege", denied.stderr)
        permissions = self.run_psql(
            "SELECT rolname FROM pg_roles WHERE right(rolname,4)='_app' "
            "AND has_database_privilege(rolname,current_database(),'CREATE');",
            database=database)
        self.assertEqual(permissions.returncode, 0, permissions.stderr)
        self.assertEqual(permissions.stdout.strip(), "")


if __name__ == "__main__":
    unittest.main()
