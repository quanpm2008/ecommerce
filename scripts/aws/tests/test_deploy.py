import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import deploy
import operations


ACCOUNT = "123456789012"
REGION = "ap-southeast-1"
DIGEST = "sha256:" + "a" * 64


def outputs():
    image_names = operations.KEYS + ("payment-simulator",)
    repositories = {name: f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/{name}" for name in image_names}
    return {
        "aws_account_id": ACCOUNT, "region": REGION, "project_start_at": "2026-01-01T00:00:00Z", "project_end_at": "2099-12-31T00:00:00Z", "forecast_total_usd": 100,
        "image_release": "b" * 40, "image_digests": {name: DIGEST for name in image_names}, "bootstrap_image_digest": DIGEST,
        "enable_applications": True, "bootstrap_repository": f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/bootstrap",
        "bootstrap_runtime_secret_arns": {r: f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{r}" for r in ("identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "simulator_app")},
        "runtime_secret_arns": {name: {"secret": f"arn:aws:ssm:{REGION}:{ACCOUNT}:parameter/ecommerce/{name}/secret"} for name in image_names if name not in ("discovery-service", "gateway-service")},
        "log_groups": {name: f"/ecs/{name}" for name in operations.KEYS + ("bootstrap",)},
        "rds_ca_bundle_base64": "cHVibGljLWNh", "artifacts_bucket": "artifacts-123", "domain_name": "shop.uet.edu.vn",
        "hosts": {"d": {"instance_id": "i-0123456789abcdef0", "private_ip": "10.42.1.40"}},
        "edge": {"maintenance_rule_arn": "arn:rule", "api_origin": "https://api.shop.uet.edu.vn", "pay_origin": "https://pay.shop.uet.edu.vn"},
        "rds": {"host": "ecommerce.x.ap-southeast-1.rds.amazonaws.com", "master_secret_arn": f"arn:aws:secretsmanager:{REGION}:{ACCOUNT}:secret:rds-master", "identifier": "ecommerce-db"},
        "observability": {"enabled": False, "probe_enabled": True, "expectation_parameter_name": "/ops/expectation", "probe_function_name": "probe", "alarm_names": []},
        "image_repositories": repositories,
        "ecs": {
            "cluster_arn": f"arn:aws:ecs:{REGION}:{ACCOUNT}:cluster/main",
            "service_names": {k: k for k in operations.KEYS},
            "task_definition_arns": {k: f"arn:aws:ecs:{REGION}:{ACCOUNT}:task-definition/{k}:1" for k in operations.KEYS},
            "bootstrap_task_definition_arn": f"arn:aws:ecs:{REGION}:{ACCOUNT}:task-definition/bootstrap:1",
            "subnet_ids": ["subnet-a", "subnet-b"], "security_group_ids": {k: f"sg-{i:08d}" for i,k in enumerate(operations.KEYS)},
            "bootstrap_security_group_id": "sg-000000aa",
        },
    }


class ManifestAws:
    def __init__(self, document): self.document = document
    def call(self, args, **kwargs):
        self.args = args
        return json.dumps(self.document)


class DeployTests(unittest.TestCase):
    def test_valid_output_contract_rejects_placeholder_or_missing_service(self):
        fixture = outputs()
        deploy.validate_outputs(fixture)
        del fixture["ecs"]["service_names"]["finance-service"]
        with self.assertRaisesRegex(operations.OperationError, "exactly nine"):
            deploy.validate_outputs(fixture)

    def test_runtime_secrets_require_only_the_eight_credential_bearing_containers(self):
        fixture = outputs()
        deploy.validate_outputs(fixture)
        for missing in fixture["runtime_secret_arns"]:
            broken = {**fixture, "runtime_secret_arns": {key: value for key, value in fixture["runtime_secret_arns"].items() if key != missing}}
            with self.assertRaisesRegex(operations.OperationError, "exactly eight"):
                deploy.validate_outputs(broken)

    def test_ssm_mode_requires_private_contract_and_preserves_public_task_egress(self):
        fixture=outputs()
        fixture["access_mode"]="ssm"
        fixture.pop("domain_name")
        fixture["edge"]={"api_origin":"https://localhost:8443","pay_origin":"https://localhost:8444",
                         "alb_arn":None,"listener_arn":None,"maintenance_rule_arn":None,
                         "ssm_target_instance_id":fixture["hosts"]["d"]["instance_id"],
                         "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"},
                         "public_ingress_security_group_ids":["sg-a","sg-b","sg-c"],"vpc_id":"vpc-1"}
        deploy.validate_outputs(fixture)
        self.assertEqual(json.loads(deploy.network_config(fixture))["awsvpcConfiguration"]["assignPublicIp"],"ENABLED")
        for key,value in (("api_origin","http://localhost:8443"),("pay_origin","https://localhost:9444")):
            broken={**fixture,"edge":{**fixture["edge"],key:value}}
            with self.assertRaisesRegex(operations.OperationError,"exact loopback HTTPS"):
                deploy.validate_outputs(broken)
        broken={**fixture,"access_mode":"public"}
        with self.assertRaisesRegex(operations.OperationError,"domain"):
            deploy.validate_outputs(broken)
        broken={**fixture,"access_mode":"typo"}
        with self.assertRaisesRegex(operations.OperationError,"access_mode"):
            deploy.validate_outputs(broken)

    def test_public_contract_still_rejects_placeholder_domains_and_nonmatching_origins(self):
        fixture=outputs()
        fixture["domain_name"]="shop.example.net"
        with self.assertRaisesRegex(operations.OperationError,"placeholder"):
            deploy.validate_outputs(fixture)
        fixture=outputs()
        fixture["edge"]["pay_origin"]="https://pay.other.example"
        with self.assertRaisesRegex(operations.OperationError,"exactly match"):
            deploy.validate_outputs(fixture)

    def test_cloudfront_mode_requires_same_real_https_edge_and_internal_http_origin(self):
        fixture=outputs()
        fixture["access_mode"]="cloudfront"
        fixture["domain_name"]=None
        fixture["edge"]={"api_origin":"https://d123abc.cloudfront.net","pay_origin":"https://d123abc.cloudfront.net",
                         "cloudfront_domain_name":"d123abc.cloudfront.net","cloudfront_distribution_id":"E123ABC","vpc_origin_id":"vo-123",
                         "alb_arn":"arn:alb","alb_scheme":"internal","listener_arn":"arn:http80","listener_port":80,"maintenance_rule_arn":"arn:rule","maintenance_priority":1,
                         "gateway_target_group_arn":"arn:gateway","simulator_target_group_arn":"arn:simulator","alb_security_group_id":"sg-alb",
                         "ssm_target_instance_id":fixture["hosts"]["d"]["instance_id"],
                         "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"}}
        deploy.validate_outputs(fixture)
        for patch in ({"cloudfront_domain_name":"fake.example"},
                      {"pay_origin":"https://else.cloudfront.net"},
                      {"listener_port":443},
                      {"alb_scheme":"internet-facing"},
                      {"ssm_remote_hosts":{"gateway":"arbitrary.internal","simulator":"payment-service.ecommerce.internal"}}):
            broken={**fixture,"edge":{**fixture["edge"],**patch}}
            with self.assertRaises(operations.OperationError):
                deploy.validate_outputs(broken)
        broken={**fixture,"domain_name":"shop.example.com"}
        with self.assertRaisesRegex(operations.OperationError,"domain_name absent"):
            deploy.validate_outputs(broken)

    def test_api_gateway_mode_requires_exact_public_endpoint_and_private_origin(self):
        fixture=outputs()
        fixture["access_mode"]="api_gateway"
        fixture["domain_name"]=None
        endpoint="https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com"
        fixture["edge"]={
            "api_gateway_id":"ybgsjo6u0k","api_gateway_endpoint":endpoint,"api_gateway_vpc_link_id":"vpclink-1",
            "api_gateway_integration_id":"integration-1","api_gateway_stage_name":"$default",
            "api_gateway_vpc_link_security_group_id":"sg-vpc-link","api_origin":endpoint,"pay_origin":endpoint,
            "alb_arn":"arn:alb","alb_scheme":"internal","listener_arn":"arn:http80","listener_port":80,
            "maintenance_rule_arn":"arn:rule","maintenance_priority":1,"gateway_target_group_arn":"arn:gateway",
            "simulator_target_group_arn":"arn:simulator","alb_security_group_id":"sg-alb","vpc_id":"vpc-1",
            "trusted_cidrs":["10.42.0.0/16"],"ssm_target_instance_id":fixture["hosts"]["d"]["instance_id"],
            "ssm_remote_hosts":{"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"}}
        deploy.validate_outputs(fixture)
        for key,value in (("api_gateway_endpoint","https://internal.example"),
                          ("api_gateway_endpoint","https://other123.execute-api.ap-southeast-1.amazonaws.com"),
                          ("api_origin","https://other.execute-api.ap-southeast-1.amazonaws.com"),
                          ("alb_scheme","internet-facing"),("listener_port",443)):
            broken={**fixture,"edge":{**fixture["edge"],key:value}}
            with self.subTest(key=key),self.assertRaises(operations.OperationError):
                deploy.validate_outputs(broken)
    def test_oneoff_network_uses_bootstrap_or_service_scoped_security_group(self):
        fixture = outputs()
        self.assertEqual(json.loads(deploy.network_config(fixture))["awsvpcConfiguration"]["securityGroups"], ["sg-000000aa"])
        self.assertEqual(json.loads(deploy.network_config(fixture, "payment-service"))["awsvpcConfiguration"]["securityGroups"], [fixture["ecs"]["security_group_ids"]["payment-service"]])

    def test_manifest_requires_all_immutable_repository_digests(self):
        fixture = outputs()
        manifest = {"release": fixture["image_release"], "account": ACCOUNT, "region": REGION,
                    "images": {name: {"repository": fixture["image_repositories"][name], "digest": DIGEST} for name in fixture["image_digests"]},
                    "bootstrap": {"repository": fixture["bootstrap_repository"], "digest": DIGEST}}
        deploy.verify_manifest(ManifestAws(manifest), fixture)
        manifest["images"]["payment-service"]["digest"] = "latest"
        with self.assertRaisesRegex(operations.OperationError, "digest mismatch"):
            deploy.verify_manifest(ManifestAws(manifest), fixture)

    def test_instrumented_release_requires_the_exact_two_collector_images(self):
        fixture = outputs()
        repositories = {
            kind: f"{ACCOUNT}.dkr.ecr.{REGION}.amazonaws.com/ecommerce/cloud-course/observability-{kind}"
            for kind in ("sanitizer", "cwagent")
        }
        fixture["observability"].update(enabled=True, image_repositories=repositories,
                                        image_digests=dict.fromkeys(repositories, DIGEST))
        manifest = {"release": fixture["image_release"], "account": ACCOUNT, "region": REGION,
                    "images": {name: {"repository": fixture["image_repositories"][name], "digest": DIGEST}
                               for name in fixture["image_digests"]},
                    "bootstrap": {"repository": fixture["bootstrap_repository"], "digest": DIGEST}}
        with self.assertRaisesRegex(operations.OperationError, "collector images do not match"):
            deploy.verify_manifest(ManifestAws(manifest), fixture)
        manifest["observability_images"] = {
            kind: {"repository": repo, "digest": DIGEST} for kind, repo in repositories.items()
        }
        deploy.verify_manifest(ManifestAws(manifest), fixture)
        fixture["observability"]["image_digests"]["cwagent"] = "sha256:" + "b" * 64
        with self.assertRaisesRegex(operations.OperationError, "collector images do not match"):
            deploy.verify_manifest(ManifestAws(manifest), fixture)

    def test_bootstrap_requires_exact_role_mapping_not_container_keys(self):
        fixture = outputs()
        fixture["bootstrap_runtime_secret_arns"] = {"payment-service": "arn:wrong"}
        with self.assertRaisesRegex(operations.OperationError, "exactly eight"):
            deploy.validate_outputs(fixture)


class PublicationAws:
    def __init__(self):
        self.objects = {}

    def json(self, args, **kwargs):
        key = args[args.index("--key") + 1] if "--key" in args else None
        if args[:2] == ["s3api", "put-object"]:
            if "--if-none-match" in args and key in self.objects:
                raise operations.OperationError("object already exists")
            self.objects[key] = Path(args[args.index("--body") + 1]).read_bytes()
            return {"ETag": '"fixture"'}
        if args[:2] == ["s3api", "list-objects-v2"]:
            prefix = args[args.index("--prefix") + 1]
            return {"Contents": [{"Key": name} for name in sorted(self.objects) if name.startswith(prefix)][:1]}
        raise AssertionError(args)

    def call(self, args, **kwargs):
        key = args[args.index("--key") + 1]
        if args[:2] == ["s3api", "get-object"]:
            Path(args[-1]).write_bytes(self.objects[key])
            return "{}"
        if args[:2] == ["s3api", "copy-object"]:
            source = args[args.index("--copy-source") + 1].split("/", 1)[1]
            self.objects[key] = self.objects[source]
            return "{}"
        raise AssertionError(args)


class DeploymentPublicationTests(unittest.TestCase):
    def test_current_previous_and_repeat_publication_preserve_rollback_manifest(self):
        aws = PublicationAws()
        first = outputs()
        deploy.publish_deployment_manifest(aws, first)
        first_pointer = aws.objects["releases/current.json"]
        self.assertNotIn("releases/previous.json", aws.objects)
        self.assertEqual(json.loads(first_pointer)["task_definitions"], first["ecs"]["task_definition_arns"])
        second = outputs()
        second["image_release"] = "c" * 40
        deploy.publish_deployment_manifest(aws, second)
        self.assertEqual(aws.objects["releases/previous.json"], first_pointer)
        self.assertEqual(json.loads(aws.objects["releases/current.json"])["release"], second["image_release"])
        before = aws.objects.copy()
        deploy.publish_deployment_manifest(aws, second)
        self.assertEqual(aws.objects, before)

    def test_conflicting_immutable_manifest_cannot_change_current_or_previous(self):
        aws = PublicationAws()
        first = outputs()
        deploy.publish_deployment_manifest(aws, first)
        before = aws.objects.copy()
        first["ecs"]["task_definition_arns"]["payment-service"] += "corrupt-revision"
        with self.assertRaisesRegex(operations.OperationError, "different deployment data"):
            deploy.publish_deployment_manifest(aws, first)
        self.assertEqual(aws.objects, before)


if __name__ == "__main__":
    unittest.main()
