#!/usr/bin/env python3
"""Build and exercise the pinned production JVM images on an isolated local stack."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[3]
OBS = Path(__file__).resolve().parent
SERVICES = {
    "discovery-service": ("discovery-service", 8761, None, None),
    "gateway-service": ("gateway-service", 8081, None, None),
    "identity-service": ("identity-service", 8083, "identity", "identity_app"),
    "product-service": ("product-service", 8087, "public", "product_app"),
    "cart-service": ("cart-service", 8080, "cart", "cart_app"),
    "order-service": ("order-service", 8085, "orders", "order_app"),
    "payment-service": ("payment-service", 8086, "payment_service", "payment_app"),
    "finance-service": ("finance-service", 8082, "finance", "finance_app"),
    "notification-service": ("notification-service", 8084, "notification", "notification_app"),
    "assistant-service": ("assistant-service", 8088, "assistant", "assistant_app"),
}


def run(args: list[str], *, cwd: Path = ROOT, env: dict[str, str] | None = None,
        capture: bool = False, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(args, cwd=cwd, env=env, text=True, check=check,
                          stdout=subprocess.PIPE if capture else None,
                          stderr=subprocess.STDOUT if capture else None)


def gateway_request(command, env, path, headers, *, body=None):
    args = ["exec", "-T", "gateway-service", "curl", "-sS", "--max-time", "10",
            "-o", "/dev/null", "-w", "%{http_code}"]
    for key, value in headers.items():
        args += ["-H", f"{key}: {value}"]
    if body is not None:
        args += ["--data-binary", body]
    return int(run(command + args + ["http://127.0.0.1:8081" + path],
                   env=env, capture=True).stdout)


def otlp_fixture(sentinel: str, trace_id: str, span_id: str) -> tuple[dict, dict]:
    now = str(time.time_ns())
    attribute = lambda key, value: {"key": key, "value": {"stringValue": value}}
    resource = {"attributes": [attribute("service.name", "gateway-service"),
                               attribute("deployment.environment", "local-smoke")]}
    sensitive = [
        attribute("http.request.method", "GET"),
        {"key": "http.response.status_code", "value": {"intValue": "500"}},
        attribute("http.method", "GET"),
        {"key": "http.status_code", "value": {"intValue": "500"}},
        attribute("db.system", "postgresql"),
        attribute("http.url", f"https://example.invalid/{sentinel}?q={sentinel}"),
        attribute("http.target", f"/{sentinel}?q={sentinel}"),
        attribute("url.full", f"https://example.invalid/{sentinel}?q={sentinel}"),
        attribute("url.path", f"/{sentinel}"), attribute("url.query", sentinel),
        attribute("db.statement", sentinel), attribute("db.query.text", sentinel),
        attribute("http.request.header.authorization", sentinel), attribute("user.id", sentinel),
        attribute("http.request.header.cookie", sentinel), attribute("http.request.body", sentinel),
        attribute("http.response.body", sentinel), attribute("requestId", sentinel),
        attribute("aws.local.service", "gateway-service"),
        attribute("http.route", "/api/v1/categories"),
        attribute("aws.local.operation", f"GET /{sentinel}"),
        attribute("aws.remote.operation", f"GET /{sentinel}"),
        attribute("aws.remote.service", sentinel),
        attribute("aws.span.kind", "SERVER"),
    ]
    traces = {"resourceSpans": [{"resource": resource, "scopeSpans": [{"scope": {"name": "smoke-fixture"},
        "spans": [{"traceId": trace_id, "spanId": span_id, "name": f"GET /{sentinel}",
                   "kind": 2, "startTimeUnixNano": now, "endTimeUnixNano": str(int(now) + 1_000_000),
                   "attributes": sensitive,
                   "events": [{"timeUnixNano": now, "name": "exception", "attributes": [
                       attribute("exception.type", "FixtureError"), attribute("exception.message", sentinel),
                       attribute("exception.stacktrace", sentinel)]}],
                   "status": {"code": 2, "message": sentinel}}]}]}]}
    metrics = {"resourceMetrics": [{"resource": resource, "scopeMetrics": [{"scope": {"name": "smoke-fixture"},
        "metrics": [{"name": "Latency", "unit": "ms", "gauge": {"dataPoints": [{
            "timeUnixNano": now, "asDouble": 17.25,
            "attributes": sensitive,
        }]}}]}]}]}
    return traces, metrics




def compose_file(pins: dict, project: str) -> dict:
    services: dict = {}
    for name, (context, port, schema, role) in SERVICES.items():
        sanitizer_name = "sanitizer-" + name
        env = {
            "SPRING_PROFILES_INCLUDE": "observability-json",
            "APP_ENVIRONMENT": "local-smoke",
            "APP_RELEASE": "smoke-fixture",
            "OTEL_SERVICE_NAME": name,
            "OTEL_RESOURCE_ATTRIBUTES": "deployment.environment=local-smoke,service.version=smoke-fixture",
            "OTEL_AWS_APPLICATION_SIGNALS_ENABLED": "true",
            "OTEL_AWS_APPLICATION_SIGNALS_RUNTIME_ENABLED": "false",
            "OTEL_AWS_APPLICATION_SIGNALS_PRESIGNED_URL_ATTRIBUTION_ENABLED": "false",
            "OTEL_METRICS_EXPORTER": "none",
            "OTEL_LOGS_EXPORTER": "none",
            "OTEL_EXPORTER_OTLP_PROTOCOL": "http/protobuf",
            "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT": f"http://{sanitizer_name}:4318/v1/traces",
            "OTEL_AWS_APPLICATION_SIGNALS_EXPORTER_ENDPOINT": f"http://{sanitizer_name}:4318/v1/metrics",
            "OTEL_PROPAGATORS": "tracecontext,xray",
            "OTEL_TRACES_SAMPLER": "parentbased_traceidratio",
            "OTEL_TRACES_SAMPLER_ARG": "1.0",
            "JAVA_TOOL_OPTIONS": "-XX:MaxRAMPercentage=60.0 -XX:+ExitOnOutOfMemoryError -javaagent:/opt/otel/aws-opentelemetry-agent.jar",
            "SPRING_APPLICATION_JSON": json.dumps({"eureka": {"client": {"serviceUrl": {
                "defaultZone": "http://discovery-service:8761/eureka/"}}}}),
        }
        if role:
            env.update({
                "SPRING_DATASOURCE_URL": f"jdbc:postgresql://postgres:5432/ecommerce?currentSchema={schema}",
                "SPRING_DATASOURCE_USERNAME": role,
                "SPRING_DATASOURCE_PASSWORD": "smoke-only",
                "NOTIFICATION_DATABASE_URL": f"jdbc:postgresql://postgres:5432/ecommerce?currentSchema={schema}",
                "NOTIFICATION_DATABASE_USERNAME": role,
                "NOTIFICATION_DATABASE_PASSWORD": "smoke-only",
            })
        env.update({
            "KAFKA_BOOTSTRAP_SERVERS": "kafka:9092",
            "PRODUCT_MEDIA_ENDPOINT": "http://seaweed:8333",
            "PRODUCT_MEDIA_PUBLIC_ENDPOINT": "http://seaweed:8333",
            "IDENTITY_MEDIA_ENDPOINT": "http://seaweed:8333",
            "CART_KAFKA_ENABLED": "true",
            "OTEL_BSP_SCHEDULE_DELAY": "500",
            "OTEL_METRIC_EXPORT_INTERVAL": "1000",
        })
        env["EUREKA_INSTANCE_PREFER_IP_ADDRESS"] = "true"
        env["EUREKA_CLIENT_REGISTRY_FETCH_INTERVAL_SECONDS"] = "2"
        env["EUREKA_CLIENT_INITIAL_INSTANCE_INFO_REPLICATION_INTERVAL_SECONDS"] = "2"
        if name == "assistant-service":
            env["ASSISTANT_LLM_ENABLED"] = "false"
        if name == "gateway-service":
            env["GATEWAY_JWT_JWK_SET_URI"] = "http://identity-service:8083/.well-known/jwks.json"
        if name == "payment-service":
            env.update({
                "PAYMENT_PROVIDER_BASE_URL": "http://127.0.0.1:8089",
                "PAYMENT_PROVIDER_CREDENTIAL_HEADER": "X-Provider-Key",
                "PAYMENT_PROVIDER_CREDENTIAL": "smoke-provider-key-0123456789",
                "PAYMENT_PROVIDER_WEBHOOK_SECRET": "smoke-webhook-secret-0123456789",
            })
        svc = {
            "build": {"context": str(ROOT / context), "args": {
                "ADOT_VERSION": pins["adot"]["version"], "ADOT_SHA256": pins["adot"]["sha256"]}},
            "environment": env,
            "platform": "linux/amd64",
            "healthcheck": {"test": ["CMD-SHELL", f"curl -fsS http://localhost:{port}/actuator/health || exit 1"],
                            "interval": "10s", "timeout": "4s", "retries": 30, "start_period": "120s"},
            "mem_limit": "1g",
        }
        services[name] = svc
        services[sanitizer_name] = {
            "build": {"context": str(OBS / "sanitizer"), "args": {"BASE_IMAGE": pins["sanitizer"]["image"]}},
            "environment": {"OTEL_SERVICE_NAME": name, "APP_ENVIRONMENT": "local-smoke",
                            "OTLP_LISTEN": "0.0.0.0:4318", "OTLP_TARGET": "http://sink:4318"},
            "platform": "linux/amd64",
            "mem_limit": "256m",
        }
    services["payment-simulator"] = {
        "build": {"context": str(ROOT / "payment-simulator")},
        "network_mode": "service:payment-service",
        "environment": {"SPRING_PROFILES_INCLUDE": "observability-json", "APP_ENVIRONMENT": "local-smoke",
                        "APP_RELEASE": "smoke-fixture", "KAFKA_BOOTSTRAP_SERVERS": "kafka:9092",
                        "SIMULATOR_CREDENTIAL": "smoke-provider-key-0123456789",
                        "SIMULATOR_WEBHOOK_SECRET": "smoke-webhook-secret-0123456789",
                        "SIMULATOR_DB_URL": "jdbc:postgresql://postgres:5432/ecommerce",
                        "SIMULATOR_DB_USERNAME": "simulator_app", "SIMULATOR_DB_PASSWORD": "smoke-only",
                        "SIMULATOR_DB_SCHEMA": "payment_simulator",
                        "SIMULATOR_WEBHOOK_URL": "http://127.0.0.1:8086/api/v1/payments/webhooks/demo-provider"},
        "depends_on": {"postgres": {"condition": "service_healthy"},
                       "kafka": {"condition": "service_healthy"}}, "mem_limit": "512m",
        "healthcheck": {"test": ["CMD-SHELL", "curl -fsS http://localhost:8089/__sim/health || exit 1"],
                        "interval": "10s", "timeout": "4s", "retries": 30, "start_period": "30s"},
    }
    return {"name": project, "services": services, "networks": {"default": {"internal": True}}}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--services", choices=("all",), default="all")
    parser.add_argument("--keep", action="store_true", help="keep isolated containers for inspection")
    args = parser.parse_args()
    pins = json.loads((OBS / "versions.json").read_text())
    project = "obs-smoke-" + uuid.uuid4().hex[:10]
    env = os.environ.copy()
    for key in list(env):
        if key.startswith(("AWS_", "AMAZON_")) or key in ("AWS_PROFILE", "AWS_DEFAULT_PROFILE"):
            env.pop(key)
    env.update({"COMPOSE_PROJECT_NAME": project, "SANITIZER_IMAGE": pins["sanitizer"]["image"]})
    with tempfile.TemporaryDirectory(prefix=project + "-") as td:
        empty_env = Path(td) / "empty.env"
        empty_env.write_text("")
        generated = Path(td) / "apps.json"
        sink_dir = Path(td) / "sink"
        sink_dir.mkdir()
        sink_dir.chmod(0o777)  # The pinned collector runs as a non-root UID in Docker.
        env["OBS_SMOKE_SINK_DIR"] = str(sink_dir)
        generated.write_text(json.dumps(compose_file(pins, project)))
        command = ["docker", "compose", "--env-file", str(empty_env),
                   "-f", str(OBS / "compose.smoke.yaml"), "-f", str(generated)]
        try:
            run(command + ["build", "--pull"], env=env)
            base_services = ["sink", "postgres", "kafka", "seaweed"]
            run(command + ["up", "-d", "--wait", "--wait-timeout", "360", *base_services], env=env)
            sink_deadline = time.monotonic() + 30
            while time.monotonic() < sink_deadline:
                ready = run(command + ["logs", "--no-color", "sink"], env=env,
                            capture=True, check=False).stdout
                if "Everything is ready" in ready:
                    break
                time.sleep(1)
            else:
                raise RuntimeError("local OTLP sink did not report readiness")

            app_names = [*SERVICES, "payment-simulator"]
            sanitizer_names = [f"sanitizer-{name}" for name in SERVICES]
            run(command + ["up", "-d", "--no-deps", "--wait", "--wait-timeout", "360", *app_names], env=env)
            run(command + ["exec", "-T", "postgres", "psql", "-v", "ON_ERROR_STOP=1",
                           "-U", "postgres", "-d", "ecommerce", "-c",
                           "REVOKE CREATE ON DATABASE ecommerce FROM payment_app"], env=env)
            outage_request_id = "smoke-outage-" + uuid.uuid4().hex
            outage_sentinel = "smoke-collector-down-" + uuid.uuid4().hex

            def probe_app(app: str) -> None:
                _, port, _, _ = SERVICES[app]
                path = "/" if app == "discovery-service" else "/__observability_probe?sentinel=smoke-private-value"
                probe = run(command + ["exec", "-T", app, "curl", "-sS",
                                       "-H", "Authorization: Bearer smoke-auth-sentinel",
                                       "-H", "Cookie: smoke-cookie-sentinel",
                                       "-o", "/dev/null", "-w", "%{http_code}",
                                       f"http://127.0.0.1:{port}{path}"], env=env, capture=True)
                if not re.fullmatch(r"[234][0-9]{2}", probe.stdout.strip()):
                    raise RuntimeError(f"{app} probe failed: {probe.stdout.strip()}")
            def wait_collectors() -> None:
                deadline = time.monotonic() + 30
                while time.monotonic() < deadline:
                    all_ready = True
                    for service in sanitizer_names:
                        running = run(command + ["ps", "--status", "running", "--services", service],
                                      env=env, capture=True, check=False).stdout.splitlines()
                        probe = run(command + ["exec", "-T", "gateway-service", "curl", "-sS",
                                               "-o", "/dev/null", "-w", "%{http_code}",
                                               "-H", "Content-Type: application/json",
                                               "--data-binary", '{"resourceSpans":[]}',
                                               f"http://{service}:4318/v1/traces"],
                                    env=env, capture=True, check=False).stdout.strip()
                        if service not in running or probe != "200":
                            all_ready = False
                            break
                    if all_ready:
                        return
                    time.sleep(1)
                raise RuntimeError("not every per-service sanitizer accepted an OTLP readiness request")

            # Apps boot healthy without a collector; they do not wait for telemetry sidecars.
            for app in SERVICES:
                probe_app(app)
            run(command + ["up", "-d", "--wait", *sanitizer_names], env=env)
            wait_collectors()
            deadline = time.monotonic() + 75
            while gateway_request(command, env, "/api/v1/categories", {}) != 200:
                if time.monotonic() >= deadline:
                    raise RuntimeError("Gateway could not route to Product with collectors up")
                time.sleep(2)
            run(command + ["stop", *sanitizer_names], env=env)
            for app in SERVICES:
                probe_app(app)
            code = gateway_request(command, env, f"/api/v1/categories?sentinel={outage_sentinel}",
                                   {"X-Request-Id": outage_request_id})
            if code not in (200, 204):
                raise RuntimeError(f"Gateway API failed while its collector was stopped: HTTP {code}")
            # Collector loss does not affect APIs or audit logging; restoration handles only new data.
            run(command + ["up", "-d", "--wait", *sanitizer_names], env=env)
            wait_collectors()
            recovered_at_ns = time.time_ns()
            for app in SERVICES:
                probe_app(app)
            request_id = "smoke-request-" + uuid.uuid4().hex
            sentinel = "smoke-otlp-secret-" + uuid.uuid4().hex
            code = gateway_request(command, env, f"/api/v1/categories?probe={sentinel}",
                                   {"X-Request-Id": request_id, "Cookie": f"smoke={sentinel}"})
            if code not in (200, 204):
                raise RuntimeError(f"Gateway→Product request returned HTTP {code}")
            print(f"Gateway→Product request passed (HTTP {code})")
            if gateway_request(command, env, f"/{sentinel}/unmatched",
                               {"Content-Type": "text/plain"}, body=sentinel) != 404:
                raise RuntimeError("Gateway changed the unmatched POST contract")

            trace_id = uuid.uuid4().hex
            fixture_span_id = uuid.uuid4().hex[:16]
            trace_fixture, metric_fixture = otlp_fixture(sentinel, trace_id, fixture_span_id)
            fixture_paths = []
            for name, payload in (("traces", trace_fixture), ("metrics", metric_fixture)):
                fixture_path = Path(td) / f"otlp-{name}.json"
                fixture_path.write_text(json.dumps(payload))
                fixture_paths.append((name, fixture_path))
            gateway_container = run(command + ["ps", "-q", "gateway-service"], env=env,
                                    capture=True).stdout.strip()
            if not gateway_container:
                raise RuntimeError("Gateway container ID unavailable for OTLP privacy fixture")
            for name, fixture_path in fixture_paths:
                container_path = f"/tmp/observability-{name}.json"
                run(["docker", "cp", str(fixture_path), f"{gateway_container}:{container_path}"], env=env)
                response = run(command + ["exec", "-T", "gateway-service", "curl", "-sS", "-o", "/dev/null",
                                          "-w", "%{http_code}", "-H", "Content-Type: application/json",
                                          "--data-binary", f"@{container_path}",
                                          f"http://sanitizer-gateway-service:4318/v1/{name}"],
                               env=env, capture=True)
                if response.stdout.strip() != "200":
                    raise RuntimeError(f"OTLP {name} privacy fixture rejected: HTTP {response.stdout.strip()}")
            def read_resources(signal):
                target = sink_dir / f"{signal}.json"
                if not target.is_file():
                    return []
                resources = []
                for line in target.read_text().splitlines():
                    try:
                        resources.extend(json.loads(line).get("resource" + signal.title(), []))
                    except json.JSONDecodeError:
                        continue  # The exporter may still be writing the final line.
                return resources

            def attributes(record):
                return {entry["key"]: next(iter(entry["value"].values()))
                        for entry in record.get("attributes", []) if entry.get("value")}

            def service(resource):
                return attributes(resource["resource"]).get("service.name")

            expected_services = set(SERVICES)
            next_probe_at = time.monotonic() + 8
            deadline = time.monotonic() + 90
            while True:
                traces, metrics = read_resources("spans"), read_resources("metrics")
                span_services = {service(resource) for resource in traces for scope in resource["scopeSpans"]
                                 if scope.get("scope", {}).get("name") != "smoke-fixture"
                                 and any(int(span.get("startTimeUnixNano", 0)) >= recovered_at_ns
                                         for span in scope["spans"])}
                spans = [(service(resource), span) for resource in traces
                         for scope in resource["scopeSpans"] for span in scope["spans"]]
                metric_points = [(service(resource), scope.get("scope", {}).get("name"), metric["name"], point)
                                 for resource in metrics for scope in resource["scopeMetrics"]
                                 for metric in scope["metrics"] for data in metric.values() if isinstance(data, dict)
                                 for point in data.get("dataPoints", [])]
                metric_services = {name for name, scope, metric, point in metric_points
                                   if scope != "smoke-fixture" and metric in {"Latency", "Error", "Fault"}
                                   and int(point.get("timeUnixNano", 0)) >= recovered_at_ns
                                   and attributes(point).get("aws.local.service") == name}
                fixture_span = next((span for _, span in spans if span["traceId"] == trace_id), None)
                if (span_services == metric_services == expected_services and fixture_span
                        and any(scope == "smoke-fixture" and point.get("asDouble") == 17.25
                                for _, scope, _, point in metric_points)):
                    break
                if time.monotonic() >= deadline:
                    raise RuntimeError(
                        f"OTLP sink lacks expected service/fixture telemetry; "
                        f"trace services={sorted(filter(None, span_services))}; "
                        f"metric services={sorted(filter(None, metric_services))}")
                if time.monotonic() >= next_probe_at:
                    for app in sorted(expected_services - (span_services & metric_services)):
                        probe_app(app)
                    next_probe_at = time.monotonic() + 8
                time.sleep(2)

            telemetry = json.dumps([traces, metrics])
            privacy_sentinels = ("smoke-private-value", "smoke-auth-sentinel", "smoke-cookie-sentinel",
                                 outage_sentinel, sentinel)
            if any(value in telemetry for value in privacy_sentinels):
                raise RuntimeError("OTLP sink received an unsanitized sentinel")
            if fixture_span["spanId"] != fixture_span_id or not {
                "http.route", "http.request.method", "http.response.status_code",
                "http.method", "http.status_code", "db.system",
            } <= attributes(fixture_span).keys():
                raise RuntimeError("Sanitizer changed the fixture span ID or removed permitted attributes")
            fixture_attributes = attributes(fixture_span)
            if (fixture_attributes.get("aws.remote.operation") != "REMOTE"
                    or fixture_attributes.get("aws.remote.service") != "other"):
                raise RuntimeError("Sanitizer did not normalize the fixture dependency labels")
            for service_name, record in spans + [(name, point) for name, _, _, point in metric_points]:
                a = attributes(record)
                if ("aws.local.operation" in a and a["aws.local.operation"] not in
                        {f"{kind} {service_name}" for kind in ("HTTP", "MESSAGING", "INTERNAL")}):
                    raise RuntimeError(f"{service_name} produced unbounded Application Signals operations")
                if ("aws.remote.operation" in a and a["aws.remote.operation"] != "REMOTE"
                        or "aws.local.service" in a and a["aws.local.service"] != service_name
                        or "aws.remote.service" in a and a["aws.remote.service"] not in
                        expected_services | {"postgresql", "kafka", "s3", "other"}):
                    raise RuntimeError(f"{service_name} produced an unbounded dependency label")
            sanitizer_logs = run(command + ["logs", "--no-color", *sanitizer_names], env=env,
                                 capture=True, check=False).stdout
            app_logs = run(command + ["logs", "--no-color", *SERVICES.keys()], env=env,
                           capture=True, check=False).stdout
            for value in privacy_sentinels:
                if value in sanitizer_logs or value in app_logs:
                    raise RuntimeError(f"collector or application diagnostics exposed sentinel: {value}")

            def audit_records(service, expected_request_id):
                output = run(command + ["logs", "--no-color", service], env=env,
                             capture=True, check=False).stdout
                records = []
                for line in output.splitlines():
                    start = line.find("{")
                    if start >= 0:
                        try:
                            record = json.loads(line[start:])
                        except json.JSONDecodeError:
                            continue
                        if record.get("requestId") == expected_request_id:
                            records.append(record)
                return records

            gateway_audits = audit_records("gateway-service", request_id)
            product_audits = audit_records("product-service", request_id)
            if not audit_records("gateway-service", outage_request_id):
                raise RuntimeError("Gateway did not emit a JSON audit during the collector outage")
            gateway_trace_ids = {record.get("trace_id") for record in gateway_audits if record.get("trace_id")}
            product_trace_ids = {record.get("trace_id") for record in product_audits if record.get("trace_id")}
            matching_trace_ids = gateway_trace_ids & product_trace_ids
            if not gateway_audits or not product_audits or not matching_trace_ids:
                raise RuntimeError("Gateway/Product JSON audits lack the explicit shared requestId and trace_id")

            gateway_clients = [span for name, span in spans if name == "gateway-service"
                               and span["name"] == "HTTP CLIENT" and span["traceId"] in matching_trace_ids]
            product_servers = [span for name, span in spans if name == "product-service"
                               and span["name"] == "HTTP SERVER" and span["traceId"] in matching_trace_ids]
            if not any(client["spanId"] == server.get("parentSpanId") and client["traceId"] == server["traceId"]
                       for client in gateway_clients for server in product_servers):
                raise RuntimeError("Gateway HTTP CLIENT and Product HTTP SERVER do not share a trace and parent span ID")
            # Ensure the started service inventory is exact; simulator is independently not instrumented.
            result = run(command + ["ps", "--services"], env=env, capture=True)
            actual = set(result.stdout.splitlines())
            expected = set(SERVICES) | {f"sanitizer-{name}" for name in SERVICES} | {
                "payment-simulator", "postgres", "kafka", "seaweed", "sink"}
            if expected != actual:
                raise RuntimeError(f"Compose service inventory mismatch: {sorted(expected ^ actual)}")
            print(f"All {len(SERVICES)} production service containers, {len(SERVICES)} sanitizers, and simulator are running.")
            return 0
        except (OSError, subprocess.CalledProcessError, RuntimeError, KeyError, ValueError):
            run(command + ["ps", "--all"], env=env, check=False)
            run(command + ["logs", "--tail", "60", "--no-color"], env=env, check=False)
            raise
        finally:
            if not args.keep:
                run(command + ["down", "--volumes", "--remove-orphans", "--rmi", "local"], env=env, check=False)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, subprocess.CalledProcessError, RuntimeError, KeyError, ValueError) as exc:
        print(f"observability smoke failed: {exc}", file=sys.stderr)
        raise SystemExit(1)
