#!/usr/bin/env python3
"""Create isolated ecommerce PostgreSQL roles/schemas using task-scoped AWS credentials."""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path

DATABASE = os.environ.get("DATABASE_NAME", "ecommerce")
ROLE_SCHEMAS = {
    "identity_app": "identity",
    "product_app": "public",
    "cart_app": "cart",
    "order_app": "orders",
    "payment_app": "payment_service",
    "finance_app": "finance",
    "notification_app": "notification",
    "simulator_app": "payment_simulator",
    "assistant_app": "assistant",
}


class BootstrapError(Exception):
    pass


def run(args: list[str], *, input_text: str | None = None, env: dict[str, str] | None = None) -> str:
    result = subprocess.run(args, input=input_text, text=True, capture_output=True, env=env, check=False)
    if result.returncode:
        # psql diagnostic output can contain SQL or values; expose only a SQLSTATE.
        match = re.search(r"(?:SQLSTATE|SQL state:\s*)([0-9A-Z]{5})", result.stderr, re.IGNORECASE)
        detail = f" SQLSTATE={match.group(1)}" if match else ""
        raise BootstrapError(f"database operation failed{detail}")
    return result.stdout


def aws_json(*args: str) -> dict:
    try:
        return json.loads(run(["aws", *args, "--output", "json"]))
    except (json.JSONDecodeError, BootstrapError) as exc:
        raise BootstrapError("AWS credential retrieval failed") from exc


def sql_literal(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def scram_verifier(password: str) -> str:
    salt = secrets.token_bytes(16)
    salted_password = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 4096)
    client_key = hmac.new(salted_password, b"Client Key", hashlib.sha256).digest()
    stored_key = hashlib.sha256(client_key).digest()
    server_key = hmac.new(salted_password, b"Server Key", hashlib.sha256).digest()
    encode = lambda value: base64.b64encode(value).decode("ascii")
    return f"SCRAM-SHA-256$4096:{encode(salt)}${encode(stored_key)}:{encode(server_key)}"


def validate_environment() -> tuple[dict[str, str], str, str, bytes]:
    raw = os.environ["DB_PASSWORD_PARAMETER_ARNS"]
    mapping = json.loads(raw)
    if not isinstance(mapping, dict) or set(mapping) != set(ROLE_SCHEMAS):
        raise BootstrapError("DB_PASSWORD_PARAMETER_ARNS must map all nine application roles to parameter ARNs")
    if any(not isinstance(v, str) or not v.startswith("arn:") for v in mapping.values()):
        raise BootstrapError("DB_PASSWORD_PARAMETER_ARNS contains an invalid ARN")
    master_arn = os.environ["MASTER_SECRET_ARN"]
    host = os.environ["RDS_HOST"]
    if (not master_arn.startswith("arn:") or not re.fullmatch(r"[A-Za-z0-9.-]+", host)
            or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", DATABASE)):
        raise BootstrapError("invalid master secret ARN, RDS hostname, or database name")
    ca = base64.b64decode(os.environ["RDS_CA_BUNDLE_BASE64"], validate=True)
    if not ca or b"-----BEGIN CERTIFICATE-----" not in ca:
        raise BootstrapError("invalid RDS CA bundle")
    return mapping, master_arn, host, ca


def psql(host: str, database: str, username: str, password: str, ca_path: str,
         sql: str, *, transaction: bool = False) -> str:
    env = os.environ.copy()
    env.update({"PGHOST": host, "PGPORT": "5432", "PGDATABASE": database,
                "PGUSER": username, "PGPASSWORD": password, "PGSSLMODE": "verify-full",
                "PGSSLROOTCERT": ca_path, "PGCONNECT_TIMEOUT": "5"})
    args = ["psql", "--no-psqlrc", "--set", "ON_ERROR_STOP=1", "--tuples-only", "--no-align"]
    if transaction:
        args.extend(["--single-transaction"])
    return run(args, input_text=sql, env=env)


def migration_privilege_sql(action: str, role: str) -> str:
    """The operator-approved exception is confined to a stopped Spring writer."""
    if action not in ("grant", "revoke") or role not in ROLE_SCHEMAS or role == "simulator_app":
        raise BootstrapError("invalid migration privilege action or Spring role")
    schema = ROLE_SCHEMAS[role]
    before = ""
    if action == "grant":
        before = f"""
          IF has_database_privilege('{role}', current_database(), 'CREATE') THEN
            RAISE EXCEPTION 'migration CREATE already exists; recover the previous operation first';
          END IF;
          IF EXISTS (SELECT FROM pg_stat_activity WHERE usename='{role}' AND datname=current_database()) THEN
            RAISE EXCEPTION 'migration role still has database sessions; stop its writers first';
          END IF;"""
    expected = "true" if action == "grant" else "false"
    return f"""DO $migration$
      BEGIN
        IF NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='{schema}'
                       AND pg_get_userbyid(nspowner)='{role}') THEN
          RAISE EXCEPTION 'migration schema ownership mismatch';
        END IF;
        {before}
        EXECUTE format('{action.upper()} CREATE ON DATABASE %I {"TO" if action == "grant" else "FROM"} {role}', current_database());
        IF has_database_privilege('{role}', current_database(), 'CREATE') IS DISTINCT FROM {expected} THEN
          RAISE EXCEPTION 'migration CREATE privilege verification failed';
        END IF;
      END $migration$;"""


def main() -> int:
    phase = "input"
    try:
        mapping, master_arn, host, ca = validate_environment()
        action = os.environ.get("BOOTSTRAP_ACTION", "bootstrap")
        role = os.environ.get("MIGRATION_ROLE", "")
        if action != "bootstrap":
            privilege_sql = migration_privilege_sql(action, role)
        master = aws_json("secretsmanager", "get-secret-value", "--secret-id", master_arn)
        secret_text = master.get("SecretString")
        if not isinstance(secret_text, str):
            raise BootstrapError("master secret must be a JSON SecretString")
        credentials = json.loads(secret_text)
        username = credentials.get("username")
        password = credentials.get("password")
        if not isinstance(username, str) or not isinstance(password, str) or not username or not password:
            raise BootstrapError("master secret lacks username/password")
        with tempfile.TemporaryDirectory(prefix="db-bootstrap-") as tmp:
            os.chmod(tmp, 0o700)
            ca_path = os.path.join(tmp, "rds-ca.pem")
            fd = os.open(ca_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as ca_file:
                ca_file.write(ca)
            if action != "bootstrap":
                phase = f"migration privilege {action}"
                psql(host, DATABASE, username, password, ca_path, privilege_sql, transaction=True)
                print(json.dumps({"database": DATABASE, "migration_role": role,
                                  "create": action == "grant", "status": "ready"}, separators=(",", ":")))
                return 0
            parameters = aws_json("ssm", "get-parameters", "--with-decryption", "--names", *mapping.values())
            found = {item["ARN"]: item["Value"] for item in parameters.get("Parameters", []) if "ARN" in item and "Value" in item}
            if set(found) != set(mapping.values()) or parameters.get("InvalidParameters"):
                raise BootstrapError("one or more application password parameters are unavailable")
            passwords = {role: found[arn] for role, arn in mapping.items()}
            if any(not value.strip() for value in passwords.values()):
                raise BootstrapError("application password parameter is empty")
            phase = "catalog inspection"
            inventory_sql = """SELECT n.nspname, pg_get_userbyid(n.nspowner),
              EXISTS (SELECT 1 FROM pg_class c WHERE c.relnamespace=n.oid AND c.relkind IN ('r','p') AND c.relname NOT LIKE 'pg_%')
              FROM pg_namespace n WHERE n.nspname IN ('identity','public','cart','orders','payment_service','finance','notification','payment_simulator','assistant')
              ORDER BY n.nspname;"""
            inventory = psql(host, DATABASE, username, password, ca_path, inventory_sql)
            owners: dict[str, tuple[str, bool]] = {}
            for line in inventory.splitlines():
                pieces = line.split("|")
                if len(pieces) == 3:
                    owners[pieces[0]] = (pieces[1], pieces[2] == "t")
            role_rows = psql(host, DATABASE, username, password, ca_path,
                             "SELECT rolname, rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR has_database_privilege(rolname,current_database(),'CREATE') FROM pg_roles WHERE rolname IN (" +
                             ",".join(sql_literal(role) for role in ROLE_SCHEMAS) + ");")
            if any(line.split("|")[1:] == ["t"] for line in role_rows.splitlines() if "|" in line):
                raise BootstrapError("application role has elevated database privilege")
            for role, schema in ROLE_SCHEMAS.items():
                if schema != "public" and schema in owners and owners[schema][0] != role:
                    raise BootstrapError(f"schema ownership mismatch: {schema}")
            if "public" in owners and owners["public"][0] not in ("pg_database_owner", "product_app"):
                raise BootstrapError("public schema ownership mismatch")
            if "public" in owners and owners["public"][0] != "product_app" and owners["public"][1]:
                raise BootstrapError("public schema is not pristine; refusing ownership change")
            product_count = psql(host, DATABASE, username, password, ca_path,
                                 "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews');").strip()
            if product_count not in ("0", "3"):
                raise BootstrapError(f"partial Product base schema ({product_count} of 3 tables); refusing mutation")
            if product_count == "3":
                existing_product_owners = psql(host, DATABASE, username, password, ca_path,
                    "SELECT c.relname,pg_get_userbyid(c.relowner) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews');")
                if any(line.split("|")[-1] != "product_app" for line in existing_product_owners.splitlines() if "|" in line):
                    raise BootstrapError("Product base table ownership mismatch")
            phase = "role and schema bootstrap"
            statements = ["BEGIN;"]
            for role, schema in ROLE_SCHEMAS.items():
                statements.append(f"DO $b$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname={sql_literal(role)}) THEN CREATE ROLE {role} LOGIN; END IF; END $b$;")
                statements.append(f"ALTER ROLE {role} LOGIN PASSWORD {sql_literal(scram_verifier(passwords[role]))};")
                # RDS's master has CREATEROLE but is not a PostgreSQL superuser.
                # PostgreSQL16 role administration does not imply SET ROLE.
                ownership = (
                    f"CREATE SCHEMA IF NOT EXISTS {schema} AUTHORIZATION {role}; ALTER SCHEMA {schema} OWNER TO {role};"
                    if schema != "public" else
                    ("ALTER SCHEMA public OWNER TO product_app;" if owners.get("public", (None, False))[0] != "product_app" else "") + " REVOKE CREATE ON SCHEMA public FROM PUBLIC;"
                )
                if ownership:
                    statements.append(f"""DO $ownership$
                      DECLARE had_member boolean := pg_has_role(current_user, {sql_literal(role)}, 'MEMBER');
                              had_set boolean := pg_has_role(current_user, {sql_literal(role)}, 'SET');
                      BEGIN
                        IF NOT had_set THEN
                          EXECUTE format('GRANT %I TO %I WITH SET TRUE', {sql_literal(role)}, current_user);
                        END IF;
                        {ownership}
                        IF NOT had_set THEN
                          IF had_member THEN
                            EXECUTE format('GRANT %I TO %I WITH SET FALSE', {sql_literal(role)}, current_user);
                          ELSE
                            EXECUTE format('REVOKE %I FROM %I', {sql_literal(role)}, current_user);
                          END IF;
                        END IF;
                      END $ownership$;""")
            statements.append("COMMIT;")
            psql(host, DATABASE, username, password, ca_path, "\n".join(statements))
            phase = "product schema base"
            base_sql = Path("/app/product-base.sql")
            if not base_sql.exists():
                base_sql = Path(__file__).resolve().parents[2] / "infra/aws/sql/product-base.sql"
            inspect_sql = """SELECT json_build_object(
              'tables', (SELECT json_agg(c.relname ORDER BY c.relname) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews')),
              'owners', (SELECT json_object_agg(c.relname,pg_get_userbyid(c.relowner)) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews')),
              'columns', (SELECT json_object_agg(table_name, cols) FROM (
                SELECT c.relname table_name, json_agg(json_build_array(a.attname,format_type(a.atttypid,a.atttypmod),a.attnotnull) ORDER BY a.attnum) cols
                FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_attribute a ON a.attrelid=c.oid
                WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews') AND a.attnum>0 AND NOT a.attisdropped GROUP BY c.relname) q),
              'constraints', (SELECT json_agg(conname ORDER BY conname) FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid JOIN pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname='public' AND t.relname IN ('categories','products','reviews') AND (c.contype IN ('p','f') OR c.conname IN ('uq_reviews_order_item','uq_reviews_customer_product'))),
              'indexes', (SELECT json_agg(indexname ORDER BY indexname) FROM pg_indexes WHERE schemaname='public' AND indexname IN ('idx_reviews_product_id','idx_reviews_customer_id')));"""
            raw_catalog = psql(host, DATABASE, "product_app", passwords["product_app"], ca_path, inspect_sql).strip()
            catalog = json.loads(raw_catalog) if raw_catalog else {}
            present = catalog.get("tables") or []
            if not present:
                partial = psql(host, DATABASE, "product_app", passwords["product_app"], ca_path,
                               "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN ('categories','products','reviews');").strip()
                if partial != "0":
                    raise BootstrapError("partial Product base schema; refusing mutation")
                psql(host, DATABASE, "product_app", passwords["product_app"], ca_path,
                     base_sql.read_text(encoding="utf-8"), transaction=True)
                raw_catalog = psql(host, DATABASE, "product_app", passwords["product_app"], ca_path, inspect_sql).strip()
                catalog = json.loads(raw_catalog)
            expected_columns = {
                "categories": {"category_id": "uuid", "category_name": "character varying(150)", "status": "character varying(255)", "created_at": "timestamp with time zone", "updated_at": "timestamp with time zone"},
                "products": {"product_id": "uuid", "seller_id": "uuid", "category_id": "uuid", "product_name": "character varying(255)", "description": "text", "price_vnd": "bigint", "status": "character varying(255)", "media": "jsonb", "removal_reason": "character varying(1000)", "removed_at": "timestamp with time zone", "created_at": "timestamp with time zone", "updated_at": "timestamp with time zone"},
                "reviews": {"review_id": "uuid", "product_id": "uuid", "customer_id": "uuid", "order_item_id": "uuid", "rating": "integer", "content": "character varying(1000)", "media_metadata": "jsonb", "created_at": "timestamp with time zone", "updated_at": "timestamp with time zone"},
            }
            nullable = {"description", "removal_reason", "removed_at", "content", "media_metadata", "normalized_name"}
            if set(catalog.get("tables") or []) != set(expected_columns):
                raise BootstrapError("Product base tables are incomplete or unexpected")
            if catalog.get("owners") != {table: "product_app" for table in expected_columns}:
                raise BootstrapError("Product base table ownership mismatch")
            for table, fields in expected_columns.items():
                cols = {column[0]: (column[1], column[2]) for column in catalog.get("columns", {}).get(table, [])}
                extra = set(cols) - set(fields)
                allowed_extra = {"normalized_name"} if table == "products" and extra <= {"normalized_name"} else set()
                if set(cols) - allowed_extra != set(fields) or any(cols[name][0] != kind or cols[name][1] != (name not in nullable) for name, kind in fields.items()):
                    raise BootstrapError(f"Product base table shape mismatch: {table}")
                if "normalized_name" in extra and cols["normalized_name"] != ("character varying(255)", False):
                    raise BootstrapError("Product normalized-name migration shape mismatch")
            constraints = set(catalog.get("constraints") or [])
            indexes = set(catalog.get("indexes") or [])
            required_constraints = {"categories_pkey", "products_pkey", "products_category_id_fkey", "reviews_pkey", "uq_reviews_order_item", "uq_reviews_customer_product"}
            if not required_constraints.issubset(constraints) or not {"idx_reviews_product_id", "idx_reviews_customer_id"}.issubset(indexes):
                raise BootstrapError("Product base constraints or indexes are incomplete")
            # Product V4 uses built-in translate/lower, so no non-core extension is required.
            print(json.dumps({"database": DATABASE, "schemas": list(ROLE_SCHEMAS.values()), "status": "ready"}, separators=(",", ":")))
        return 0
    except (KeyError, ValueError, OSError, BootstrapError, json.JSONDecodeError) as exc:
        state = ""
        match = re.search(r"SQLSTATE=([0-9A-Z]{5})", str(exc))
        if match:
            state = f" SQLSTATE={match.group(1)}"
        print(f"bootstrap-db: {phase} failed{state}: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
