#!/usr/bin/env python3
"""Create or reuse SSM SecureStrings; stdout contains ARNs only."""
from __future__ import annotations

import argparse
import base64
import getpass
import json
import os
import re
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path

PREFIX = "/ecommerce/cloud-course/services"
KAFKA_CLUSTER_PARAMETER = "/ecommerce/cloud-course/d/kafka/cluster-id"
SERVICES: dict[str, tuple[str, ...]] = {
    "identity-service": (
        "spring.datasource.username", "spring.datasource.password", "identity.token.signing-key",
        "identity.obligations.service-token", "identity.internal.clients.cart-service",
        "identity.internal.clients.order-service", "identity.internal.clients.product-service",
        "identity.internal.clients.payment-service", "identity.internal.clients.finance-service",
        "identity.internal.clients.notification-service",
        "identity.internal.clients.assistant-service",
    ),
    "product-service": (
        "spring.datasource.username", "spring.datasource.password", "internal.security.service-token",
        "product.order.service-token", "product.notification.service-token",
        "product.internal.tokens.order", "product.internal.tokens.cart",
    ),
    "cart-service": (
        "spring.datasource.username", "spring.datasource.password", "cart.internal.service-token",
        "cart.internal.order-token", "cart.product-token", "cart.order-token",
    ),
    "order-service": (
        "spring.datasource.username", "spring.datasource.password", "order.identity.service-token",
        "order.product.service-token", "order.cart.service-token", "order.payment.service-token",
        "order.finance.service-token", "order.internal.tokens.product", "order.internal.tokens.cart",
        "order.internal.tokens.payment", "order.internal.tokens.finance", "order.internal.tokens.identity",
        "order.checkout.quote-key",
    ),
    "payment-service": (
        "spring.datasource.username", "spring.datasource.password", "payment.order.credential",
        "payment.identity.service-token", "payment.internal.order-token", "payment.internal.finance-token",
        "payment.vnpay.tmn-code", "payment.vnpay.hash-secret",
    ),
    "finance-service": (
        "spring.datasource.username", "spring.datasource.password", "finance.identity.service-token",
        "finance.order.credential", "finance.payment.credential", "finance.internal.tokens.order",
        "finance.internal.tokens.identity",
    ),
    "notification-service": (
        "spring.datasource.username", "spring.datasource.password", "notification.internal.service-token",
        "notification.internal.clients.identity-service", "notification.internal.clients.product-service",
        "notification.internal.clients.order-service", "notification.internal.clients.payment-service",
        "notification.internal.clients.finance-service",
    ),
    "assistant-service": (
        "spring.datasource.username", "spring.datasource.password", "assistant.internal.service-token",
        "assistant.llm.api-key",
    ),
}
DB_ROLES = ("identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "assistant_app", "simulator_app")

# Each tuple represents one credential shared by all listed caller/callee properties.
SHARED = (
    ("identity-service:identity.internal.clients.cart-service", "cart-service:cart.internal.service-token"),
    ("identity-service:identity.internal.clients.order-service", "order-service:order.identity.service-token"),
    ("identity-service:identity.internal.clients.product-service", "product-service:internal.security.service-token"),
    ("identity-service:identity.internal.clients.payment-service", "payment-service:payment.identity.service-token"),
    ("identity-service:identity.internal.clients.finance-service", "finance-service:finance.identity.service-token"),
    ("identity-service:identity.internal.clients.notification-service", "notification-service:notification.internal.service-token"),
    ("order-service:order.product.service-token", "product-service:product.internal.tokens.order"),
    ("product-service:product.order.service-token", "order-service:order.internal.tokens.product"),
    ("cart-service:cart.product-token", "product-service:product.internal.tokens.cart"),
    ("order-service:order.cart.service-token", "cart-service:cart.internal.order-token", "cart-service:cart.order-token", "order-service:order.internal.tokens.cart"),
    ("order-service:order.payment.service-token", "payment-service:payment.order.credential", "payment-service:payment.internal.order-token", "order-service:order.internal.tokens.payment"),
    ("order-service:order.finance.service-token", "finance-service:finance.internal.tokens.order"),
    ("finance-service:finance.order.credential", "order-service:order.internal.tokens.finance"),
    ("payment-service:payment.internal.finance-token", "finance-service:finance.payment.credential"),
    ("product-service:product.notification.service-token", "notification-service:notification.internal.clients.product-service"),
    ("identity-service:identity.obligations.service-token", "order-service:order.internal.tokens.identity",
     "finance-service:finance.internal.tokens.identity", "notification-service:notification.internal.clients.identity-service"),
    ("identity-service:identity.internal.clients.assistant-service", "assistant-service:assistant.internal.service-token"),
)


def aws_json(args: list[str], *, allow_missing: bool = False) -> dict | None:
    result = subprocess.run(["aws", *args, "--output", "json"], text=True, capture_output=True, check=False)
    if result.returncode:
        if allow_missing and "ParameterNotFound" in result.stderr:
            return None
        raise RuntimeError("AWS SSM operation failed")
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError("AWS SSM returned invalid JSON") from exc


def read_parameter(name: str) -> tuple[str, str] | None:
    result = aws_json(["ssm", "get-parameter", "--with-decryption", "--name", name], allow_missing=True)
    if result is None:
        return None
    parameter = result.get("Parameter", {})
    value, arn = parameter.get("Value"), parameter.get("ARN")
    if not isinstance(value, str) or not isinstance(arn, str) or not arn.startswith("arn:"):
        raise RuntimeError("existing SSM parameter is malformed")
    return value, arn


def store(name: str, value: str, kms_key_id: str | None) -> str:
    args = ["ssm", "put-parameter", "--name", name, "--type", "SecureString", "--value", "file:///dev/stdin"]
    if kms_key_id:
        args.extend(["--key-id", kms_key_id])
    # AWS CLI supports file://, but stdin cannot be named by that URI. Use a 0600 temporary file.
    fd, path = tempfile.mkstemp(prefix="secret-")
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as target:
            target.write(value)
        args[args.index("file:///dev/stdin")] = "file://" + path
        result = subprocess.run(["aws", *args, "--output", "json"], text=True, capture_output=True, check=False)
        if result.returncode and "ParameterAlreadyExists" not in result.stderr:
            raise RuntimeError("AWS SSM parameter creation failed")
    finally:
        try:
            os.unlink(path)
        except FileNotFoundError:
            pass
    final = read_parameter(name)
    if not final:
        raise RuntimeError("created SSM parameter could not be read")
    return final[1]


def signing_key() -> str:
    with tempfile.TemporaryDirectory(prefix="ecommerce-key-") as directory:
        os.chmod(directory, 0o700)
        key_path = Path(directory) / "identity-key.pem"
        result = subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:3072", "-out", str(key_path)], capture_output=True, check=False)
        if result.returncode:
            raise RuntimeError("RSA PKCS#8 key generation failed")
        os.chmod(key_path, 0o600)
        return key_path.read_text(encoding="ascii")


def generate_secret(key: str) -> str:
    if key == "identity.token.signing-key":
        return signing_key()
    if key == "order.checkout.quote-key":
        return base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    return secrets.token_urlsafe(48)


def ensure_kafka_cluster_id(initialize: bool) -> str:
    existing = read_parameter(KAFKA_CLUSTER_PARAMETER)
    if existing is not None:
        value, arn = existing
        if not re.fullmatch(r"[A-Za-z0-9_-]{22}", value):
            raise RuntimeError("existing Kafka cluster ID is malformed; inspect retained metadata before recovery")
        return arn
    if not initialize:
        raise RuntimeError("Kafka cluster ID is missing; use --initialize-kafka only after fresh-storage inventory")
    manifest = Path(__file__).resolve().parents[2] / "infra/aws/compose.d.yaml"
    images = re.findall(r"^\s+image:\s+(\S+)\s*$", manifest.read_text(), re.MULTILINE)
    if len(images) != 1 or not re.fullmatch(r"apache/kafka:[^@\s]+@sha256:[0-9a-f]{64}", images[0]):
        raise RuntimeError("Kafka runtime manifest must contain one pinned Kafka image")
    generated = subprocess.run(
        ["docker", "run", "--rm", "--network", "none", "--entrypoint",
         "/opt/kafka/bin/kafka-storage.sh", images[0], "random-uuid"],
        text=True, capture_output=True, check=False,
    )
    value = generated.stdout.strip()
    if generated.returncode or not re.fullmatch(r"[A-Za-z0-9_-]{22}", value):
        raise RuntimeError("pinned Kafka image could not generate a valid cluster ID")
    arn = store(KAFKA_CLUSTER_PARAMETER, value, None)
    final = read_parameter(KAFKA_CLUSTER_PARAMETER)
    if final is None or final[0] != value:
        raise RuntimeError("Kafka cluster ID changed concurrently; inspect metadata before retrying")
    return arn


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--region", required=True)
    parser.add_argument("--profile")
    parser.add_argument("--kms-key-id")
    parser.add_argument("--prompt", action="store_true", help="prompt for missing values instead of generating them")
    parser.add_argument("--initialize-kafka", action="store_true",
                        help="create a missing cluster ID only for inventoried fresh Kafka storage; never use to recover retained data")
    args = parser.parse_args()
    env = os.environ.copy()
    env["AWS_REGION"] = args.region
    env["AWS_DEFAULT_REGION"] = args.region
    if args.profile:
        env["AWS_PROFILE"] = args.profile
    os.environ.update({key: value for key, value in env.items() if key.startswith("AWS_")})
    try:
        assistant_key_path = f"{PREFIX}/assistant-service/assistant.llm.api-key"
        assistant_key_prior = read_parameter(assistant_key_path)
        if assistant_key_prior:
            assistant_api_key = assistant_key_prior[0]
        elif args.prompt:
            assistant_api_key = getpass.getpass("Gemini API key (input hidden): ")
        else:
            raise RuntimeError("assistant.llm.api-key is missing; rerun with --prompt and enter the Gemini API key")
        if not assistant_api_key.strip():
            raise RuntimeError("Gemini API key must not be empty")
        kafka_cluster_arn = ensure_kafka_cluster_id(args.initialize_kafka)
        arn_by_key: dict[str, str] = {}
        value_by_key: dict[str, str] = {}
        db_arns: dict[str, str] = {}
        db_user_arns: dict[str, str] = {}
        db_values: dict[str, str] = {}
        for role in DB_ROLES:
            user_name = role
            user_path = f"{PREFIX}/database/{role}/username"
            password_path = f"{PREFIX}/database/{role}/password"
            user_prior, password_prior = read_parameter(user_path), read_parameter(password_path)
            user_value = user_prior[0] if user_prior else user_name
            if user_value != user_name:
                raise RuntimeError(f"database username parameter does not match its role: {role}")
            password_value = password_prior[0] if password_prior else secrets.token_urlsafe(48)
            db_user_arns[role] = store(user_path, user_value, args.kms_key_id)
            db_arns[role] = store(password_path, password_value, args.kms_key_id)
            db_values[role] = password_value
        for service, keys in SERVICES.items():
            role = service.removesuffix("-service") + "_app"
            for key in keys:
                alias = f"{service}:{key}"
                if key == "spring.datasource.username":
                    arn_by_key[alias] = db_user_arns[role]
                    value_by_key[alias] = role
                elif key == "spring.datasource.password":
                    arn_by_key[alias] = db_arns[role]
                    value_by_key[alias] = db_values[role]
                else:
                    parameter = f"{PREFIX}/{service}/{key}"
                    prior = assistant_key_prior if parameter == assistant_key_path else read_parameter(parameter)
                    if prior:
                        value_by_key[alias] = prior[0]
                        arn_by_key[alias] = prior[1]
                    elif parameter == assistant_key_path:
                        value_by_key[alias] = assistant_api_key
        # Legacy bootstrap stored Finance -> Order at the Order outbound path
        # and created a separate Finance inbound parameter. Preserve both ARNs.
        outbound = "order-service:order.finance.service-token"
        inbound = "finance-service:finance.internal.tokens.order"
        reverse = "order-service:order.internal.tokens.finance"
        if (outbound in arn_by_key and inbound in arn_by_key
                and reverse not in arn_by_key and "finance-service:finance.order.credential" not in arn_by_key):
            arn_by_key[reverse] = arn_by_key.pop(outbound)
            value_by_key[reverse] = value_by_key.pop(outbound)
        # Resolve connected caller/callee aliases together, so a credential shared by
        # multiple routes is generated once and checked for disagreement before writes.
        parent = {f"{service}:{key}": f"{service}:{key}" for service, keys in SERVICES.items() for key in keys}
        def root(item: str) -> str:
            while parent[item] != item:
                parent[item] = parent[parent[item]]
                item = parent[item]
            return item
        for aliases in SHARED:
            for alias in aliases[1:]:
                parent[root(alias)] = root(aliases[0])
        components: dict[str, list[str]] = {}
        for item in parent:
            components.setdefault(root(item), []).append(item)
        for aliases in components.values():
            if len(aliases) < 2:
                continue
            existing = [(alias, value_by_key[alias], arn_by_key[alias]) for alias in aliases if alias in value_by_key]
            if existing and any(value != existing[0][1] for _, value, _ in existing[1:]):
                raise RuntimeError("shared credential parameters disagree; refusing automatic rotation")
            canonical = existing[0][1] if existing else None
            source = existing[0][0] if existing else aliases[0]
            if existing:
                canonical_arn = existing[0][2]
            else:
                key = source.split(":", 1)[1]
                canonical = getpass.getpass(f"Value for {source} (blank generates): ") if args.prompt else ""
                if not canonical:
                    canonical = generate_secret(key)
                canonical_arn = store(f"{PREFIX}/{source.replace(':', '/')}", canonical, args.kms_key_id)
            for alias in aliases:
                service, key = alias.split(":", 1)
                if key.startswith("spring.datasource."):
                    continue
                value_by_key[alias] = canonical
                arn_by_key[alias] = canonical_arn
        for service, keys in SERVICES.items():
            for key in keys:
                alias = f"{service}:{key}"
                if alias in arn_by_key:
                    continue
                name = f"{PREFIX}/{service}/{key}"
                value = value_by_key.get(alias)
                if value is None:
                    value = getpass.getpass(f"Value for {alias} (blank generates): ") if args.prompt else ""
                    if not value:
                        value = generate_secret(key)
                arn_by_key[alias] = store(name, value, args.kms_key_id)
                value_by_key[alias] = value
        runtime: dict[str, dict[str, str]] = {}
        for service, keys in SERVICES.items():
            runtime[service] = {key: arn_by_key[f"{service}:{key}"] for key in keys}
        print(json.dumps({"db_password_parameter_arns": db_arns, "runtime_secret_arns": runtime,
                          "kafka_cluster_id_parameter_arn": kafka_cluster_arn}, sort_keys=True, separators=(",", ":")))
        return 0
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"bootstrap-secrets: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
