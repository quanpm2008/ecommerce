"""deploy/ecs-deploy.py against a fake AWS. Run: python3 -m unittest discover -s deploy/tests"""
import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

spec = importlib.util.spec_from_file_location("ecs_deploy", Path(__file__).resolve().parent.parent / "ecs-deploy.py")
cd = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cd)

OLD, NEW = "a" * 40, "b" * 40
DIGEST = "sha256:" + "1" * 64


def definition(service, release=OLD, revision=1):
    def container(name, **extra):
        return {"name": name, "image": f"{name}@old", "environment": [{"name": "KEEP", "value": "x"}], "secrets": [{"name": "S"}], **extra}
    app = container(service, command=["-c", "-javaagent:/opt/otel/agent.jar"])
    app["environment"] += [{"name": "APP_RELEASE", "value": release},
                           {"name": "OTEL_RESOURCE_ATTRIBUTES", "value": f"a=b,service.version={release},c=d"}]
    containers = [app, container("cwagent")]
    return {"family": service, "taskRoleArn": "role", "containerDefinitions": containers, "revision": revision, "status": "ACTIVE",
            "taskDefinitionArn": f"arn/{service}:{revision}", "registeredBy": "terraform"}


class FakeAws:
    """Services move to the new task definition at once, except those in `broken`: the circuit breaker refuses them."""

    def __init__(self, broken=(), stopped=(), locked=False, marker=False):
        self.definitions = {f"arn/{s}:1": definition(s) for s in cd.ORDER}
        self.running = {s: f"arn/{s}:1" for s in cd.ORDER}
        self.broken, self.stopped, self.locked, self.marker = broken, stopped, locked, marker
        self.updates, self.lock_events, self.failed = [], [], {}
        self.scaling = {}  # service -> how many more times it is seen with a task still starting

    def verify_identity(self):
        pass

    def json(self, args, **_):
        return json.loads(self.call(args))

    def call(self, args, **_):
        option = lambda name: args[args.index(name) + 1]  # noqa: E731
        action = args[1]
        if action == "describe-services":
            s = option("--services")
            count = 0 if s in self.stopped else 1
            starting = self.scaling.get(s, 0) > 0
            self.scaling[s] = self.scaling.get(s, 0) - 1
            deployments = [{"taskDefinition": self.running[s], "status": "PRIMARY", "rolloutState": "COMPLETED"}]
            if s in self.failed:
                deployments.append({"taskDefinition": self.failed.pop(s), "status": "ACTIVE", "rolloutState": "FAILED",
                                    "rolloutStateReason": "tasks failed to start"})
            return json.dumps({"services": [{"status": "ACTIVE", "desiredCount": count + starting, "runningCount": count,
                                             "taskDefinition": self.running[s], "deployments": deployments}]})
        if action == "describe-task-definition":
            return json.dumps({"taskDefinition": {"status": "ACTIVE", **self.definitions[option("--task-definition")]}})
        if action == "register-task-definition":
            new = json.loads(Path(option("--cli-input-json")[len("file://"):]).read_text(encoding="utf-8"))
            revision = 1 + sum(a.startswith(f"arn/{new['family']}:") for a in self.definitions)
            arn = f"arn/{new['family']}:{revision}"
            self.definitions[arn] = new
            return json.dumps({"taskDefinition": {"taskDefinitionArn": arn}})
        if action == "update-service":
            s, arn = option("--service"), option("--task-definition")
            self.updates.append((s, arn))
            if s in self.broken and NEW in json.dumps(self.definitions[arn]):
                self.failed[s] = arn
            else:
                self.running[s] = arn
            return "{}"
        if action == "list-objects-v2":
            return json.dumps({"Contents": [{"Key": "marker"}]} if self.marker else {})
        if action == "get-login-password":
            return "password"
        raise AssertionError(f"unexpected AWS call: {args}")


class DeployTests(unittest.TestCase):
    def deploy(self, aws, *extra, changed=("order-service", "payment-service", "gateway-service"), migrations=(), smoke=None, api=True):
        def acquire(*_):
            if aws.locked:
                raise cd.OperationError("PreconditionFailed")
            aws.lock_events.append("acquire")
            return "me", "etag"
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()) as out, \
                mock.patch.multiple(cd, POLL_SECONDS=0, commit_known=lambda sha: True, git_diff=lambda *_: [],
                                    image_changed=lambda old, new, s: s in changed,
                                    migrations_between=lambda old, new, s: ["V9__x.sql"] if s in migrations else [],
                                    run=lambda cmd, **_: "CACHE_REDIS_ENABLED" if cmd[:2] == ["git", "show"] else "",
                                    api_answers=lambda origin: api,
                                    publish_image=lambda aws_, reg, name, rel, agent: f"ecr/{name}@{DIGEST}",
                                    smoke_test=smoke or (lambda origin: None), lock_acquire=acquire,
                                    lock_release=lambda *_: aws.lock_events.append("release")):
            path = Path(tmp, "r", "deploy.json")
            code = cd.main(["--release", NEW, "--registry", "ghcr.io/x", "--result", str(path), *extra], aws)
            self.output = out.getvalue()
            return code, json.loads(path.read_text(encoding="utf-8"))

    @mock.patch.dict("os.environ", REDIS_PRIMARY_ENDPOINT="ecommerce-cloud-course-redis.example.0001.apse1.cache.amazonaws.com")
    def test_redis_rollout_keeps_images_and_scopes_credentials(self):
        aws = FakeAws()
        for service in cd.REDIS_SERVICES:
            app = aws.definitions[aws.running[service]]["containerDefinitions"][0]
            app["entryPoint"] = ["/bin/bash", "-c"]
            app["environment"].append({"name": "CONFIGTREE_MAPPING", "value": '{"existing":"S"}'})
        code, _ = self.deploy(aws, "--services", "redis-config", "--release", OLD, "--dry-run")
        self.assertEqual((code, aws.updates), (0, []))
        code, _ = self.deploy(aws, "--services", "redis-config", "--release", OLD)
        self.assertEqual(code, 0)
        self.assertEqual([s for s, _ in aws.updates], ["identity-service", "product-service"])
        for service, arn in aws.updates:
            app, sidecar = aws.definitions[arn]["containerDefinitions"]
            env = {e["name"]: e["value"] for e in app["environment"]}
            self.assertEqual((app["image"], sidecar["image"], env["APP_RELEASE"]), (f"{service}@old", "cwagent@old", OLD))
            self.assertEqual((env["SPRING_DATA_REDIS_USERNAME"], env["SPRING_DATA_REDIS_SSL_ENABLED"],
                              env["CACHE_REDIS_ENABLED"]), (service, "true", "true"))
            self.assertEqual(json.loads(env["CONFIGTREE_MAPPING"]), {"existing": "S", "spring.data.redis.password": app["secrets"][1]["name"]})
            self.assertTrue(app["secrets"][1]["valueFrom"].endswith(f"/{service}/spring.data.redis.password"))
        code, _ = self.deploy(aws, "--rollback")
        self.assertEqual(code, 0)
        for service in cd.REDIS_SERVICES:
            self.assertEqual(aws.running[service], f"arn/{service}:1")

    @mock.patch.dict("os.environ", REDIS_PRIMARY_ENDPOINT="unrelated.example.apse1.cache.amazonaws.com")
    def test_redis_rejects_unrelated_endpoint(self):
        aws = FakeAws()
        code, _ = self.deploy(aws, "--services", "redis-config", "--release", OLD)
        self.assertNotEqual(code, 0)
        self.assertIn("REDIS_PRIMARY_ENDPOINT", self.output)
        self.assertEqual(aws.updates, [])

    def test_redis_rejects_image_change(self):
        aws = FakeAws()
        code, _ = self.deploy(aws, "--services", "redis-config")
        self.assertNotEqual(code, 0)
        self.assertIn("requires the running commit", self.output)
        self.assertEqual(aws.updates, [])

    def test_catalog_warmup_preserves_gateway_profile_and_limits_stock_to_cards(self):
        aws = FakeAws()
        services = ["product-service", "gateway-service"]
        for service in services:
            app = aws.definitions[aws.running[service]]["containerDefinitions"][0]
            app["environment"].append({"name": "APP_ENVIRONMENT", "value": "cloud-course"})
        aws.definitions[aws.running["gateway-service"]].update(cpu="512", memory="2048")
        app["environment"].append({"name": "SPRING_PROFILES_INCLUDE", "value": "observability-json,gateway-load-test"})
        args = ("--services", "catalog-warmup")
        self.assertNotEqual(self.deploy(aws, *args, "--dry-run")[0], 0)
        product = aws.definitions[aws.running["product-service"]]["containerDefinitions"][0]
        product["environment"].append({"name": "CACHE_REDIS_ENABLED", "value": "true"})
        code, plan = self.deploy(aws, *args, "--dry-run")
        self.assertEqual((code, plan["services"], aws.updates), (0, services, []))
        self.assertEqual(self.deploy(aws, *args)[0], 0)
        self.assertEqual([s for s, _ in aws.updates], services)
        product, gateway = [{e["name"]: e["value"] for e in
                             aws.definitions[aws.running[s]]["containerDefinitions"][0]["environment"]} for s in services]
        self.assertEqual(product["PRODUCT_INVENTORY_CACHE_TTL_MS"], "5000")
        self.assertEqual(product["PRODUCT_INVENTORY_CACHE_ENABLED"], "true")
        self.assertEqual(product["PRODUCT_INVENTORY_CACHE_INCLUDE_DETAIL"], "false")
        self.assertEqual(gateway["GATEWAY_WARMUP_ENABLED"], "true")
        task = aws.definitions[aws.running["gateway-service"]]
        self.assertEqual((task["cpu"], task["memory"]), ("1024", "2048"))
        self.assertEqual(gateway["SPRING_PROFILES_INCLUDE"], "observability-json,gateway-load-test")

    def test_product_capacity_is_scoped_and_preserves_runtime_settings(self):
        aws = FakeAws()
        service = "product-service"
        task = aws.definitions[aws.running[service]]
        task.update(cpu="512", memory="3072")
        task["containerDefinitions"].append({"name": "otel-sanitizer", "image": "otel@old", "memory": 512})
        app, *sidecars = task["containerDefinitions"]
        app.update(memory=2048, stopTimeout=60, healthCheck={
            "command": ["CMD-SHELL", "curl -fsS http://127.0.0.1:8087/actuator/health || exit 1"], "interval": 10})
        app["environment"].extend([
            {"name": "APP_ENVIRONMENT", "value": "cloud-course"},
            {"name": "PRODUCT_WARMUP_ENABLED", "value": "false"},
            {"name": "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE", "value": "5"},
            {"name": "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE", "value": "1"},
            {"name": "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT", "value": "30000"},
        ])
        for sidecar in sidecars:
            sidecar["memory"] = 512
        code, preview = self.deploy(aws, "--services", "product-capacity", "--dry-run")
        self.assertEqual((code, preview["services"], aws.updates), (0, [service], []))
        self.assertIn("4096", self.output)
        self.assertEqual(self.deploy(aws, "--services", "product-capacity")[0], 0)
        self.assertEqual([name for name, _ in aws.updates], [service])
        updated = aws.definitions[aws.running[service]]
        self.assertEqual((updated["cpu"], updated["memory"]), ("2048", "4096"))
        app, *sidecars = updated["containerDefinitions"]
        env = {e["name"]: e["value"] for e in app["environment"]}
        self.assertEqual(app["memory"], 3072)
        self.assertEqual(app["stopTimeout"], 120)
        self.assertEqual(app["healthCheck"], {"interval": 10, "command": [
            "CMD-SHELL", "curl -fsS http://127.0.0.1:8087/actuator/health/liveness || exit 1"]})
        self.assertEqual(env["APP_RELEASE"], NEW)
        self.assertEqual([c["memory"] for c in sidecars], [512, 512])
        self.assertEqual((env["KEEP"], env["APP_ENVIRONMENT"], env["PRODUCT_WARMUP_ENABLED"],
                          env["SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE"],
                          env["SPRING_DATASOURCE_HIKARI_MINIMUMIDLE"],
                          env["SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT"], env["PRODUCT_DB_REQUIRED_SLOTS"]),
                         ("x", "cloud-course", "true", "15", "5", "3000", "150"))
        for suffix in ("MAXIMUM_POOL_SIZE", "MINIMUM_IDLE", "CONNECTION_TIMEOUT"):
            self.assertNotIn("SPRING_DATASOURCE_HIKARI_" + suffix, env)

    def test_product_capacity_refuses_wrong_environment_or_unsafe_size(self):
        for env, cpu, memory in (("other", "512", "3072"), ("cloud-course", "2048", "4096"),
                                 ("cloud-course", "512", "2048")):
            aws = FakeAws()
            task = aws.definitions[aws.running["product-service"]]
            task.update(cpu=cpu, memory=memory)
            task["containerDefinitions"].append({"name": "otel-sidecar", "image": "otel@old", "memory": 512})
            app = task["containerDefinitions"][0]
            app["environment"].append({"name": "APP_ENVIRONMENT", "value": env})
            for sidecar in task["containerDefinitions"][1:]:
                sidecar["memory"] = 512
            code, result = self.deploy(aws, "--services", "product-capacity", "--dry-run")
            self.assertEqual(code, 1)
            self.assertIn("limited to cloud-course" if env == "other" else "3 GiB", result["error"])
            self.assertEqual(aws.updates, [])

    def test_product_capacity_refuses_changed_sidecar_shape(self):
        aws = FakeAws()
        task = aws.definitions[aws.running["product-service"]]
        task.update(cpu="512", memory="3072")
        task["containerDefinitions"][0]["environment"].append({"name": "APP_ENVIRONMENT", "value": "cloud-course"})
        task["containerDefinitions"].append({"name": "otel-sanitizer", "image": "otel@old", "memory": 256})
        task["containerDefinitions"][1]["memory"] = 512
        code, result = self.deploy(aws, "--services", "product-capacity", "--dry-run")
        self.assertEqual(code, 1)
        self.assertIn("sidecars", result["error"])
        self.assertEqual(aws.updates, [])

    def test_gateway_load_test_and_restore_on_same_image(self):
        aws = FakeAws()
        service = "gateway-service"
        app = aws.definitions[aws.running[service]]["containerDefinitions"][0]
        app["environment"].extend([{"name": "APP_ENVIRONMENT", "value": "cloud-course"},
                                   {"name": "SPRING_PROFILES_INCLUDE", "value": "observability-json"}])
        for mode, profiles in [("gateway-load-test", "observability-json,gateway-load-test"),
                               ("gateway-protected", "observability-json")]:
            code, result = self.deploy(aws, "--services", mode)
            self.assertEqual((code, result["services"]), (0, [service]))
            updated = aws.definitions[aws.running[service]]["containerDefinitions"][0]
            env = {e["name"]: e["value"] for e in updated["environment"]}
            self.assertEqual(env["SPRING_PROFILES_INCLUDE"], profiles)
            self.assertEqual(env["APP_RELEASE"], NEW)

    def test_gateway_load_test_rejects_other_environments(self):
        aws = FakeAws()
        code, _ = self.deploy(aws, "--services", "gateway-load-test")
        self.assertNotEqual(code, 0)
        self.assertEqual(aws.updates, [])

    def test_updates_only_changed_services_gateway_last(self):
        aws = FakeAws()
        code, result = self.deploy(aws)
        self.assertEqual((code, result["status"]), (0, "success"))
        self.assertEqual([s for s, _ in aws.updates], ["order-service", "payment-service", "gateway-service"])
        self.assertEqual(aws.lock_events, ["acquire", "release"])

    def test_task_definition_keeps_everything_but_images_and_release(self):
        aws = FakeAws()
        self.deploy(aws, changed=("payment-service",))
        old, new = definition("payment-service"), aws.definitions["arn/payment-service:2"]
        images = [c["image"] for c in new["containerDefinitions"]]
        self.assertEqual(images, [f"ecr/payment-service@{DIGEST}", "cwagent@old"])
        environment = {e["name"]: e["value"] for e in new["containerDefinitions"][0]["environment"]}
        self.assertEqual(environment, {"KEEP": "x", "APP_RELEASE": NEW, "OTEL_RESOURCE_ATTRIBUTES": f"a=b,service.version={NEW},c=d"})
        self.assertEqual(new["containerDefinitions"][0]["secrets"], old["containerDefinitions"][0]["secrets"])
        self.assertFalse(set(new) & set(cd.READ_ONLY_FIELDS))
        self.assertEqual(new["containerDefinitions"][0]["dockerLabels"][cd.PREVIOUS_LABEL], "arn/payment-service:1")

    def test_assistant_promotion_and_rollback_preserve_runtime_configuration(self):
        aws = FakeAws()
        selection = "gateway-service,assistant-service,identity-service"
        code, preview = self.deploy(aws, "--services", selection, "--dry-run")
        self.assertEqual(code, 0)
        self.assertEqual(preview["services"], ["identity-service", "assistant-service", "gateway-service"])
        self.assertEqual(aws.updates, [])
        code, result = self.deploy(aws, "--services", selection)
        self.assertEqual(code, 0)
        self.assertEqual(result["services"], preview["services"])
        app, collector = aws.definitions[aws.running["assistant-service"]]["containerDefinitions"]
        self.assertEqual(app["image"], f"ecr/assistant-service@{DIGEST}")
        self.assertEqual(app["secrets"], definition("assistant-service")["containerDefinitions"][0]["secrets"])
        self.assertEqual(collector["image"], "cwagent@old")
        code, _ = self.deploy(aws, "--rollback")
        self.assertEqual(code, 0)
        self.assertEqual(aws.running["assistant-service"], "arn/assistant-service:1")

    def test_a_service_that_does_not_start_rolls_back_the_ones_before_it(self):
        aws = FakeAws(broken=("payment-service",))
        code, result = self.deploy(aws)
        self.assertEqual((code, result["rollback"]), (1, "done"))
        self.assertIn("tasks failed to start", result["error"])
        self.assertEqual(aws.running, {s: f"arn/{s}:1" for s in cd.ORDER})
        self.assertNotIn("gateway-service", [s for s, _ in aws.updates])
        self.assertEqual(aws.lock_events, ["acquire", "release"])

    def test_rolls_back_to_a_copy_when_the_running_definition_was_deregistered(self):
        aws = FakeAws(broken=("order-service",))
        aws.definitions["arn/order-service:1"]["status"] = "INACTIVE"
        code, result = self.deploy(aws, changed=("order-service",))
        self.assertEqual((code, result["rollback"]), (1, "done"))
        self.assertEqual(aws.running["order-service"], "arn/order-service:2")
        self.assertEqual(aws.definitions["arn/order-service:2"]["containerDefinitions"], definition("order-service")["containerDefinitions"])

    def test_failed_smoke_test_rolls_everything_back(self):
        def smoke(origin):
            raise cd.OperationError("smoke")
        aws = FakeAws()
        code, result = self.deploy(aws, smoke=smoke)
        self.assertEqual((code, result["rollback"]), (1, "done"))
        self.assertEqual(aws.running, {s: f"arn/{s}:1" for s in cd.ORDER})

    def test_out_of_time_starts_no_further_service_and_rolls_back(self):
        minutes = [0]

        class SlowAws(FakeAws):
            def call(self, args, **options):
                if args[1] == "update-service":
                    minutes[0] += 40
                return super().call(args, **options)
        aws = SlowAws()
        with mock.patch.object(cd.time, "monotonic", lambda: minutes[0] * 60):
            code, result = self.deploy(aws)
        self.assertEqual((code, result["rollback"]), (1, "done"))
        self.assertIn("quá 75 phút", result["error"])
        self.assertNotIn("gateway-service", [s for s, _ in aws.updates])
        self.assertEqual(aws.running, {s: f"arn/{s}:1" for s in cd.ORDER})

    def test_cancelled_run_releases_the_lock_and_names_what_is_left(self):
        def smoke(origin):
            raise KeyboardInterrupt
        aws = FakeAws()
        code, result = self.deploy(aws, smoke=smoke, changed=("order-service",))
        self.assertEqual((code, result["rollback"], result["rollback_failed"]), (1, "failed", ["order-service"]))
        self.assertEqual(aws.lock_events, ["acquire", "release"])

    def test_stops_before_any_change(self):
        cases = {
            "system off": (FakeAws(stopped=("cart-service",)), {}),
            "lock held": (FakeAws(locked=True), {}),
            "unfinished migration": (FakeAws(marker=True), {}),
            "new migration": (FakeAws(), {"migrations": ("order-service",)}),
            "API already down": (FakeAws(), {"api": False}),
        }
        for name, (aws, options) in cases.items():
            with self.subTest(name):
                code, result = self.deploy(aws, **options)
                self.assertEqual((code, result["status"]), (1, "failure"))
                self.assertEqual(aws.updates, [])
                self.assertNotIn("rollback", result)

    def test_waits_for_auto_scaling_to_settle(self):
        aws = FakeAws()
        aws.scaling["gateway-service"] = 3
        code, _ = self.deploy(aws, changed=("order-service",))
        self.assertEqual((code, [s for s, _ in aws.updates]), (0, ["order-service"]))
        self.assertIn("chờ: gateway-service", self.output)

    def test_stops_when_a_service_never_settles(self):
        aws = FakeAws()
        aws.scaling["gateway-service"] = 10 ** 6
        with mock.patch.object(cd, "STEADY_SECONDS", 0):
            code, result = self.deploy(aws)
        self.assertEqual((code, aws.updates), (1, []))
        self.assertIn("gateway-service chưa ổn định", result["error"])

    def test_allow_migrations(self):
        aws = FakeAws()
        code, result = self.deploy(aws, "--allow-migrations", migrations=("order-service",))
        self.assertEqual((code, result["migrations"]), (0, ["V9__x.sql"]))

    def test_rollback_undoes_only_the_last_run(self):
        aws = FakeAws()
        with mock.patch.object(cd.time, "strftime", side_effect=["2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z"]):
            self.deploy(aws, changed=("order-service", "cart-service"))
            for s in cd.ORDER:  # the second run starts from the first one's release
                current = aws.definitions[aws.running[s]]["containerDefinitions"][0]["environment"]
                next(e for e in current if e["name"] == "APP_RELEASE")["value"] = "c" * 40
            self.deploy(aws, changed=("cart-service",))
        self.assertEqual(aws.running["cart-service"], "arn/cart-service:3")
        code, result = self.deploy(aws, "--rollback", "--dry-run", migrations=("cart-service",))
        self.assertEqual((code, result["changes"], result["migrations"]), (0, ["cart-service: bbbbbbb → ccccccc"], ["V9__x.sql"]))
        self.assertEqual(aws.running["cart-service"], "arn/cart-service:3")
        # A broken API does not stop a rollback: it may be the reason for it.
        code, result = self.deploy(aws, "--rollback", api=False)
        self.assertEqual((code, result["rollback"], aws.running["cart-service"]), (0, "done", "arn/cart-service:2"))
        self.assertEqual(aws.running["order-service"], "arn/order-service:2")
        # Again: the run before it, which updated both.
        code, result = self.deploy(aws, "--rollback")
        self.assertEqual((code, result["services"]), (0, ["cart-service", "order-service"]))
        self.assertEqual(aws.running, {s: f"arn/{s}:1" for s in cd.ORDER})
        # Nothing by CD is left.
        code, result = self.deploy(aws, "--rollback")
        self.assertEqual(code, 1)
        self.assertIn("không có gì để rollback", result["error"])

    def test_rollback_that_fails_is_reported(self):
        aws = FakeAws()
        self.deploy(aws, changed=("cart-service", "order-service"))
        def smoke(origin):
            raise cd.OperationError("smoke")
        code, result = self.deploy(aws, "--rollback", smoke=smoke)
        self.assertEqual((code, result["error"], aws.running["cart-service"]), (1, "smoke", "arn/cart-service:1"))  # not undone again
        self.deploy(aws, changed=("cart-service",))
        with mock.patch.object(cd, "update_and_wait", side_effect=cd.OperationError("x")):
            code, result = self.deploy(aws, "--rollback")
        self.assertEqual((code, result["rollback"], result["rollback_failed"]), (1, "failed", ["cart-service"]))

    def test_dry_run_changes_nothing_and_takes_no_lock(self):
        aws = FakeAws()
        code, result = self.deploy(aws, "--dry-run", migrations=("order-service",))
        self.assertEqual((code, aws.updates, aws.lock_events), (0, [], []))
        self.assertIn("allow_migrations", self.output)
        self.assertTrue(result["blocked"])
        _, result = self.deploy(aws, "--dry-run", "--allow-migrations", migrations=("order-service",))
        self.assertNotIn("blocked", result)

    def test_wallet_hotfix_requires_exact_service_release_and_digest(self):
        for service, release, image in (
            ("finance-service", cd.WALLET_RELEASE, f"ecr/finance-service@{DIGEST}"),
            ("finance-service", "another-hotfix", cd.WALLET_IMAGE),
            ("order-service", cd.WALLET_RELEASE, cd.WALLET_IMAGE),
        ):
            with self.subTest(service=service, release=release):
                task = definition(service, release)
                task["containerDefinitions"][0]["image"] = image
                with self.assertRaises(cd.OperationError):
                    cd.running_release(task, service)

    def test_wallet_hotfix_compares_migrations_against_verified_base(self):
        task = definition("finance-service", cd.WALLET_RELEASE)
        task["containerDefinitions"][0]["image"] = cd.WALLET_IMAGE
        old = cd.running_release(task, "finance-service")
        self.assertTrue(cd.image_changed(old, cd.WALLET_BASE, "finance-service"))
        with mock.patch.object(cd, "commit_known", return_value=True), \
                mock.patch.object(cd, "git_diff", return_value=["V9__new.sql"]) as diff:
            self.assertEqual(cd.migrations_between(old, NEW, "finance-service"), ["V9__new.sql"])
            diff.assert_called_once_with(cd.WALLET_BASE, NEW, ["finance-service/src/main/resources/db/migration"])

    def test_service_list(self):
        aws = FakeAws()
        self.deploy(aws, "--services", "cart-service, discovery-service")
        self.assertEqual([s for s, _ in aws.updates], ["discovery-service", "cart-service"])
        code, result = self.deploy(FakeAws(), "--services", "carts")
        self.assertEqual(code, 1)
        self.assertIn("carts", result["error"])


class PublishTests(unittest.TestCase):
    def publish(self, in_ecr, labels, ghcr=DIGEST):
        commands = []

        def run(command, **_):
            commands.append(command)
            if "{{json .Image}}" in command:
                return json.dumps({"config": {"Labels": labels}})
            return ghcr if "{{.Manifest.Digest}}" in command else ""
        aws = mock.Mock()
        aws.call.side_effect = lambda args, check=True, **_: DIGEST if in_ecr or check else ""
        with mock.patch.object(cd, "run", run), contextlib.redirect_stdout(io.StringIO()):
            return cd.publish_image(aws, "ghcr.io/x", "cart-service", NEW, True), commands

    def test_copies_the_tested_image(self):
        image, commands = self.publish(False, {cd.AGENT_LABEL: "2.33.0"})
        self.assertTrue(image.endswith(f"/ecommerce/cloud-course/cart-service@{DIGEST}"))
        self.assertEqual(commands[-1][-1], "ghcr.io/x/cart-service:sha-bbbbbbb")
        self.assertTrue(commands[-1][-2].endswith(f"/cart-service:cd-{NEW}"))  # the bare SHA is release.sh's tag

    def test_reuses_an_image_already_in_ecr(self):
        self.assertEqual(self.publish(True, None)[1], [])

    def test_refuses_an_image_without_the_agent_or_with_another_digest(self):
        with self.assertRaisesRegex(cd.OperationError, "OpenTelemetry"):
            self.publish(False, None)
        with self.assertRaisesRegex(cd.OperationError, "GHCR has"):
            self.publish(False, {cd.AGENT_LABEL: "2.33.0"}, ghcr="sha256:" + "2" * 64)


if __name__ == "__main__":
    unittest.main()
