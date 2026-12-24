mock_provider "aws" {
  override_during = plan
  mock_data "aws_availability_zones" { defaults = { names = ["ap-southeast-1a", "ap-southeast-1b"] } }
  mock_data "aws_ami" { defaults = { id = "ami-0123456789abcdef0" } }
  mock_data "aws_rds_engine_version" { defaults = { version = "16.6" } }
  mock_resource "aws_sns_topic" { defaults = { arn = "arn:aws:sns:ap-southeast-1:123456789012:operations" } }
  mock_resource "aws_cloudwatch_log_group" { defaults = { arn = "arn:aws:logs:ap-southeast-1:123456789012:log-group:mock" } }
  mock_resource "aws_sqs_queue" { defaults = { arn = "arn:aws:sqs:ap-southeast-1:123456789012:ecommerce-cloud-course-checkout-expiry", url = "https://sqs.ap-southeast-1.amazonaws.com/123456789012/ecommerce-cloud-course-checkout-expiry" } }
  mock_resource "aws_s3_bucket" { defaults = { arn = "arn:aws:s3:::mock-bucket", bucket_regional_domain_name = "mock-bucket.s3.ap-southeast-1.amazonaws.com" } }
  mock_resource "aws_iam_openid_connect_provider" { defaults = { arn = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com" } }
  mock_resource "aws_cloudfront_origin_access_control" { defaults = { id = "E1234567890" } }
  mock_resource "aws_cloudfront_function" { defaults = { arn = "arn:aws:cloudfront::123456789012:function/test-spa" } }
  mock_resource "aws_security_group" { defaults = { id = "sg-00000000000000001" } }
  mock_resource "aws_instance" { defaults = { id = "i-0123456789abcdef0" } }
  mock_resource "aws_ecs_task_definition" { defaults = { arn = "arn:aws:ecs:ap-southeast-1:123456789012:task-definition/mock:1" } }
  mock_resource "aws_ecr_repository" { defaults = { arn = "arn:aws:ecr:ap-southeast-1:123456789012:repository/mock", repository_url = "123456789012.dkr.ecr.ap-southeast-1.amazonaws.com/mock" } }
  mock_data "aws_ec2_managed_prefix_list" { defaults = { id = "pl-0123456789abcdef0" } }
  mock_resource "aws_cloudfront_vpc_origin" { defaults = { id = "origin-id" } }
  mock_resource "aws_cloudfront_distribution" { defaults = { id = "distribution-id", domain_name = "d111111abcdef8.cloudfront.net" } }
  mock_resource "aws_ebs_volume" { defaults = { id = "vol-0123456789abcdef0" } }
  mock_resource "aws_lb" {
    defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:loadbalancer/app/edge/1234567890123456", arn_suffix = "app/edge/1234567890123456", zone_id = "Z1234567890", dns_name = "edge.ap-southeast-1.elb.amazonaws.com" }
  }
  mock_resource "aws_lb_listener" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:listener/app/edge/1234567890123456/1234567890123456" } }
  mock_resource "aws_lb_target_group" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:targetgroup/mock/1234567890123456", arn_suffix = "targetgroup/mock/1234567890123456" } }
  mock_resource "aws_subnet" { defaults = { id = "subnet-0123456789abcdef0" } }
  mock_resource "aws_apigatewayv2_api" { defaults = { id = "api123abc", api_endpoint = "https://api123abc.execute-api.ap-southeast-1.amazonaws.com" } }
  mock_resource "aws_apigatewayv2_vpc_link" { defaults = { id = "vpc-link-123abc" } }
  mock_resource "aws_apigatewayv2_integration" { defaults = { id = "integration-123abc" } }
  mock_resource "aws_acm_certificate" {
    defaults = {
      arn = "arn:aws:acm:ap-southeast-1:123456789012:certificate/12345678-1234-1234-1234-123456789012"
      domain_validation_options = [
        { domain_name = "api.example.test", resource_record_name = "_api.api.example.test", resource_record_type = "CNAME", resource_record_value = "_api.acm-validations.aws" },
        { domain_name = "pay.example.test", resource_record_name = "_pay.pay.example.test", resource_record_type = "CNAME", resource_record_value = "_pay.acm-validations.aws" }
      ]
    }
  }
  mock_resource "aws_acm_certificate_validation" { defaults = { certificate_arn = "arn:aws:acm:ap-southeast-1:123456789012:certificate/12345678-1234-1234-1234-123456789012" } }
  mock_resource "aws_db_instance" {
    defaults = { master_user_secret = [{ secret_arn = "arn:aws:secretsmanager:ap-southeast-1:123456789012:secret:db-test", kms_key_id = "mock-key", secret_status = "active" }] }
  }
}
override_resource {
  override_during = plan
  target          = aws_security_group.alb
  values          = { id = "sg-00000000000000001" }
}
override_resource {
  override_during = plan
  target          = aws_security_group.host["a"]
  values          = { id = "sg-00000000000000002" }
}
override_resource {
  override_during = plan
  target          = aws_security_group.host["b"]
  values          = { id = "sg-00000000000000003" }
}
override_resource {
  override_during = plan
  target          = aws_security_group.host["c"]
  values          = { id = "sg-00000000000000004" }
}
override_resource {
  override_during = plan
  target          = aws_security_group.host["d"]
  values          = { id = "sg-00000000000000005" }
}
override_resource {
  override_during = plan
  target          = aws_security_group.database
  values          = { id = "sg-00000000000000006" }
}
variables {
  aws_account_id            = "123456789012"
  project_start_at          = "2026-12-01T00:00:00Z"
  project_end_at            = "2027-01-01T00:00:00Z"
  domain_name               = "example.test"
  frontend_origin           = "https://shop.example.test"
  contact_email             = "operator@example.test"
  image_release             = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
  ubuntu_ami_id             = "ami-0123456789abcdef0"
  postgres_engine_version   = "16.6"
  final_snapshot_identifier = "ecommerce-final-fixture"
  forecast_total_usd        = 100
  retain_legacy_app_hosts  = true
  retain_legacy_simulator_volume = true
  enable_applications = false
  image_digests = { for name in ["discovery-service", "gateway-service", "identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service", "assistant-service"] : name => format("sha256:%064d", 1) }
  bootstrap_image_digest = format("sha256:%064d", 2)
  rds_ca_bundle_pem = "-----BEGIN CERTIFICATE-----\nZm9v\n-----END CERTIFICATE-----"
  runtime_secret_arns = {
    identity-service = { for key in ["spring.datasource.username", "spring.datasource.password", "identity.token.signing-key", "identity.obligations.service-token", "identity.internal.clients.cart-service", "identity.internal.clients.order-service", "identity.internal.clients.product-service", "identity.internal.clients.payment-service", "identity.internal.clients.finance-service", "identity.internal.clients.notification-service", "identity.internal.clients.assistant-service"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/identity-service/${replace(key, ".", "-")}" }
    product-service = { for key in ["spring.datasource.username", "spring.datasource.password", "internal.security.service-token", "product.order.service-token", "product.notification.service-token", "product.internal.tokens.order", "product.internal.tokens.cart"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/product-service/${replace(key, ".", "-")}" }
    cart-service = { for key in ["spring.datasource.username", "spring.datasource.password", "cart.internal.service-token", "cart.internal.order-token", "cart.product-token", "cart.order-token"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/cart-service/${replace(key, ".", "-")}" }
    order-service = { for key in ["spring.datasource.username", "spring.datasource.password", "order.identity.service-token", "order.product.service-token", "order.cart.service-token", "order.payment.service-token", "order.finance.service-token", "order.internal.tokens.product", "order.internal.tokens.cart", "order.internal.tokens.payment", "order.internal.tokens.finance", "order.internal.tokens.identity", "order.checkout.quote-key"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/order-service/${replace(key, ".", "-")}" }
    payment-service = { for key in ["spring.datasource.username", "spring.datasource.password", "payment.order.credential", "payment.identity.service-token", "payment.internal.order-token", "payment.internal.finance-token", "payment.vnpay.tmn-code", "payment.vnpay.hash-secret"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/payment-service/${replace(key, ".", "-")}" }
    finance-service = { for key in ["spring.datasource.username", "spring.datasource.password", "finance.identity.service-token", "finance.order.credential", "finance.payment.credential", "finance.internal.tokens.order", "finance.internal.tokens.identity"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/finance-service/${replace(key, ".", "-")}" }
    notification-service = { for key in ["spring.datasource.username", "spring.datasource.password", "notification.internal.service-token", "notification.internal.clients.identity-service", "notification.internal.clients.product-service", "notification.internal.clients.order-service", "notification.internal.clients.payment-service", "notification.internal.clients.finance-service"] : key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/notification-service/${replace(key, ".", "-")}" }
    assistant-service = {
      for key in ["spring.datasource.username", "spring.datasource.password", "assistant.internal.service-token", "assistant.llm.api-key"] :
      key => "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/${key == "assistant.internal.service-token" ? "identity-service/identity-internal-clients-assistant-service" : "assistant-service/${replace(key, ".", "-")}"}"
    }
  }
  bootstrap_runtime_secret_arns = {
    identity_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/identity-service/spring-datasource-password"
    product_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/product-service/spring-datasource-password"
    cart_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/cart-service/spring-datasource-password"
    order_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/order-service/spring-datasource-password"
    payment_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/payment-service/spring-datasource-password"
    finance_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/finance-service/spring-datasource-password"
    notification_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/notification-service/spring-datasource-password"
    simulator_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/payment-simulator/db-password"
    assistant_app = "arn:aws:ssm:ap-southeast-1:123456789012:parameter/ecommerce/cloud-course/services/assistant-service/spring-datasource-password"
  }
}
run "approved_private_topology" {
  command = plan
  assert {
    condition     = length(aws_instance.host) == 4 && length(aws_eip_association.host) == 4 && alltrue([for subnet in aws_subnet.public : !subnet.map_public_ip_on_launch]) && alltrue([for host in aws_instance.host : host.metadata_options[0].http_tokens == "required" && host.credit_specification[0].cpu_credits == "standard" && one(host.root_block_device).encrypted])
    error_message = "PLAN step4: retain exactly four encrypted IMDSv2/standard-credit hosts with separately assigned EIPs."
  }
  assert {
    condition     = length(aws_subnet.public) == 2 && aws_subnet.public["one"].availability_zone != aws_subnet.public["two"].availability_zone && length(aws_subnet.database) == 2 && aws_vpc_endpoint.s3.vpc_endpoint_type == "Gateway"
    error_message = "ALB needs two AZs; DB subnets and free-hourly S3 gateway endpoint must remain separate."
  }
  assert {
    condition     = alltrue([for rule in aws_vpc_security_group_ingress_rule.public_edge : rule.security_group_id == aws_security_group.alb.id && contains([80, 443], rule.from_port) && rule.cidr_ipv4 == "0.0.0.0/0"]) && alltrue([for rule in aws_vpc_security_group_ingress_rule.service : rule.cidr_ipv4 == null && rule.cidr_ipv6 == null && rule.referenced_security_group_id != null])
    error_message = "PLAN step4: only ALB80/443 may have Internet ingress; service/DB ingress must reference security groups."
  }
  assert {
    condition     = aws_vpc_security_group_ingress_rule.service["alb_gateway"].from_port == 8081 && aws_vpc_security_group_ingress_rule.service["alb_gateway"].referenced_security_group_id == aws_security_group.alb.id && aws_vpc_security_group_ingress_rule.service["alb_simulator"].from_port == 8089 && aws_vpc_security_group_ingress_rule.service["alb_simulator"].referenced_security_group_id == aws_security_group.alb.id && length([for flow in local.service_flows : flow if contains([8081, 8089], flow.port)]) == 2
    error_message = "Gateway8081 and simulator8089 must receive only SG ALB, not host subnet or public CIDRs."
  }
  assert {
    condition     = aws_lb.edge[0].ip_address_type == "ipv4" && !aws_lb.edge[0].internal && aws_lb.edge[0].preserve_host_header && !aws_lb.edge[0].enable_xff_client_port && aws_lb.edge[0].xff_header_processing_mode == "append" && !one(aws_lb.edge[0].access_logs).enabled
    error_message = "ALB trust contract: append final XFF, no client port, preserve Host; token-bearing access logs must stay disabled."
  }
  assert {
    condition     = aws_lb_listener.http[0].default_action[0].type == "fixed-response" && aws_lb_listener.http[0].default_action[0].fixed_response[0].status_code == "404" && aws_lb_listener.https[0].default_action[0].type == "fixed-response" && aws_lb_listener.https[0].default_action[0].fixed_response[0].status_code == "404"
    error_message = "No default forward/redirect: unknown HTTP/HTTPS hosts must remain404."
  }
  assert {
    condition     = aws_lb_listener_rule.maintenance[0].priority < aws_lb_listener_rule.api[0].priority && aws_lb_listener_rule.maintenance[0].action[0].fixed_response[0].status_code == "503" && aws_lb_listener_rule.api[0].action[0].type == "forward"
    error_message = "Maintenance503 must precede serving forwards; gateway TG must remain attached to forwarding rules even during maintenance."
  }
  assert {
    condition     = one([for condition in aws_lb_listener_rule.api[0].condition : condition.path_pattern if length(condition.path_pattern) > 0])[0].values == toset(["/api/v1/*"])
    error_message = "Public API path must not expose health, internal or simulator control paths."
  }
  assert {
    condition     = aws_lb_target_group.gateway[0].target_type == "ip" && aws_lb_target_group.gateway[0].load_balancing_cross_zone_enabled == "true" && aws_lb_target_group.gateway[0].health_check[0].path == "/actuator/health"
    error_message = "Keep cross-zone routing and private health checks for gateway target."
  }
  assert {
    condition     = aws_lb_target_group.gateway[0].slow_start == 60
    error_message = "Ramp new Gateway targets over one minute after startup health succeeds."
  }
  assert {
    condition     = !aws_db_instance.main.publicly_accessible && !aws_db_instance.main.multi_az && aws_db_instance.main.storage_encrypted && aws_db_instance.main.manage_master_user_password && aws_db_instance.main.password == null && aws_db_instance.main.deletion_protection && !aws_db_instance.main.skip_final_snapshot && aws_db_instance.main.backup_retention_period == 7 && aws_db_instance.main.allocated_storage == 20
    error_message = "RDS must stay private/managed-password, encrypted and protected with seven-day backups/final snapshot."
  }
  assert {
    condition     = alltrue([for volume in aws_ebs_volume.data : volume.encrypted]) && aws_ebs_volume.data["c"].size == 5 && aws_ebs_volume.data["d"].size == 30 && alltrue([for bucket in [aws_s3_bucket.media, aws_s3_bucket.artifacts] : !bucket.force_destroy]) && alltrue([for block in aws_s3_bucket_public_access_block.private : block.block_public_policy && block.block_public_acls && block.ignore_public_acls && block.restrict_public_buckets])
    error_message = "Preserve encrypted persistent disks and private non-force-destroy buckets."
  }
  assert {
    condition     = toset(keys(aws_iam_role_policy.media)) == toset(["a", "b"]) && jsondecode(aws_iam_role_policy.media["a"].policy).Statement[1].Resource == ["${aws_s3_bucket.media.arn}/avatars/*"] && toset(jsondecode(aws_iam_role_policy.media["b"].policy).Statement[1].Resource) == toset(["${aws_s3_bucket.media.arn}/tmp/product_media/*", "${aws_s3_bucket.media.arn}/tmp/review_media/*"])
    error_message = "A/B object permissions must stay within their prefixes; C/D cannot receive media policy."
  }
  assert {
    condition     = alltrue([for role in aws_iam_role_policy.runtime : length([for statement in jsondecode(role.policy).Statement : statement if statement.Effect == "Deny" && statement.Sid == "NeverAccessTerraformState"]) == 1]) && alltrue([for repo in aws_ecr_repository.service : repo.image_tag_mutability == "IMMUTABLE"])
    error_message = "Runtime roles must be denied Terraform state; ECR releases must remain immutable."
  }
  assert {
    condition     = aws_budgets_budget.project.time_unit == "CUSTOM" && aws_budgets_budget.project.limit_amount == "200" && length(aws_budgets_budget.project.notification) == 5 && alltrue([for script in local.host_user_data : length(script) <= 16384])
    error_message = "Keep the total-project200USD budget and fit bootstrap within EC2 user-data limits."
  }
  assert {
    condition = length(local.application_services) == 10 && length(local.repositories) == 11 && length(aws_cloudwatch_log_group.service) == 12 && length(aws_service_discovery_service.application) == 10 && aws_ecs_cluster.main.name == local.name && aws_ecr_repository.bootstrap.name == "ecommerce/cloud-course/deployment-bootstrap" && length(aws_ecs_task_definition.application) == 0 && length(aws_ecs_service.application) == 0
    error_message = "Step 2 defines ten ECS services/eleven app images/twelve retained log groups and private discovery, with task definitions gated off before image digests are enabled."
  }
  assert {
    condition = keys(aws_volume_attachment.data) == ["d"] && aws_ebs_volume.data["c"].size == 5 && !contains([for statement in jsondecode(aws_iam_role_policy.runtime["d"].policy).Statement : statement.Sid], "PullOwnImages")
    error_message = "The protected simulator disk stays detached, and Kafka host D has no application image pull permission."
  }
  assert {
    condition = { for flow in local.task_ingress : flow.target => flow.port if flow.source == "assistant-service" } == {
      discovery-service = 8761, identity-service = 8083, product-service = 8087, cart-service = 8080,
      order-service = 8085, payment-service = 8086, finance-service = 8082, database = 5432
    }
    error_message = "Assistant needs discovery, its six HTTP dependencies and RDS only."
  }
  assert {
    condition     = alltrue([for rule in aws_vpc_security_group_ingress_rule.task : rule.cidr_ipv4 == null && rule.cidr_ipv6 == null && rule.referenced_security_group_id != null]) && alltrue([for rule in aws_vpc_security_group_egress_rule.task : rule.cidr_ipv4 == null && rule.cidr_ipv6 == null && rule.referenced_security_group_id != null]) && aws_vpc_security_group_ingress_rule.task["alb_gateway"].referenced_security_group_id == aws_security_group.alb.id && toset([for key, flow in local.task_ingress : flow.source if flow.target == "host_d"]) == toset(["identity-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service"])
    error_message = "Task ingress and egress are SG-reference-only, public task ports are ALB-only, and exactly the Kafka clients can reach host D."
  }
  assert {
    condition = local.observability_probe_enabled && aws_lambda_function.observability_probe[0].handler == "probe.handler" && aws_lambda_function.observability_probe[0].timeout == 10 && aws_lambda_function.observability_probe[0].memory_size == 128 && aws_cloudwatch_event_rule.observability_probe[0].schedule_expression == "rate(1 minute)" && aws_ssm_parameter.observability_expectation[0].name == "/ecommerce/cloud-course/operations/observability-expectation"
    error_message = "Public API probe must be scheduled each minute, use the approved handler/runtime limits, and own the canonical expectation parameter."
  }
  assert {
    condition = aws_cloudwatch_metric_alarm.expected_up[0].metric_name == "ExpectedUp" && aws_cloudwatch_metric_alarm.expected_up[0].threshold == 0 && aws_cloudwatch_metric_alarm.expected_up[0].treat_missing_data == "notBreaching" && length(aws_cloudwatch_composite_alarm.target_serving) == 4 && aws_cloudwatch_composite_alarm.target_serving["gateway-errors"].alarm_rule == "ALARM(\"${local.name}-gateway-errors\") AND ALARM(\"${local.name}-expected-up\")" && length(aws_cloudwatch_composite_alarm.elb_errors_serving) == 1
    error_message = "Target/ALB paging must be gated by expected-up rather than send raw downtime alarms during maintenance."
  }
}
run "fresh_install_omits_all_legacy_app_hosts_and_simulator_disk" {
  command = plan
  variables {
    retain_legacy_app_hosts       = false
    retain_legacy_simulator_volume = false
  }
  assert {
    condition     = keys(local.hosts) == ["d"] && keys(local.data_disks) == ["d"] && keys(aws_volume_attachment.data) == ["d"] && keys(aws_iam_role_policy.media) == []
    error_message = "A fresh setup provisions only Kafka host D and its EBS volume, with no legacy app hosts, media host roles, or simulator disk."
  }
}
run "redis_is_private_and_scoped_to_reference_data" {
  command = plan
  variables {
    enable_applications      = true
    redis_credential_version = 1
    redis_passwords = {
      identity-service = sha256("test-identity")
      product-service  = sha256("test-product")
    }
  }
  assert {
    condition = (
      aws_elasticache_replication_group.redis[0].transit_encryption_mode == "required" &&
      strcontains(aws_elasticache_user.redis["product-service"].access_string, "~ecommerce:product:seller-display:v1:* -@all +mget") &&
      !strcontains(aws_elasticache_user.redis["identity-service"].access_string, "ecommerce:product:") &&
      aws_elasticache_replication_group.redis[0].at_rest_encryption_enabled &&
      keys(aws_vpc_security_group_ingress_rule.redis) == ["identity-service", "product-service"] &&
      keys(aws_vpc_security_group_egress_rule.redis) == ["identity-service", "product-service"] &&
      alltrue([for service, arns in local.task_execution_secret_arns :
        length([for arn in arns : arn if endswith(arn, "/spring.data.redis.password")]) == (contains(["product-service", "identity-service"], service) ? 1 : 0)
      ])
    )
    error_message = "Redis must require TLS and expose its network and credentials only to Product and Identity."
  }
}

run "enabled_fargate_service_inventory" {
  command = plan
  variables { enable_applications = true }
  assert {
    condition     = length(aws_ecs_task_definition.application) == 10 && length(aws_ecs_service.application) == 10 && sum([for task in aws_ecs_task_definition.application : length(jsondecode(task.container_definitions))]) == 10
    error_message = "The enabled application release defines ten ECS services and ten app containers, without payment-simulator."
  }
  assert {
    condition = local.bootstrap_password_arns_aligned && toset([
      for secret in one(jsondecode(aws_ecs_task_definition.application["assistant-service"].container_definitions)).secrets : secret.name
    ]) == toset(["CONFIG_SECRET_SPRING_DATASOURCE_USERNAME", "CONFIG_SECRET_SPRING_DATASOURCE_PASSWORD", "CONFIG_SECRET_ASSISTANT_INTERNAL_SERVICE_TOKEN", "CONFIG_SECRET_ASSISTANT_LLM_API_KEY"])
    error_message = "Assistant must have its scoped runtime secrets, Gemini key, paired Identity service-token secret and aligned bootstrap DB password."
  }
  assert {
    condition = alltrue([for key, service in aws_ecs_service.application : service.task_definition == aws_ecs_task_definition.application[key].arn]) && alltrue([for task in aws_ecs_task_definition.application : task.skip_destroy])
    error_message = "Each ECS service must launch its matching immutable task definition."
  }
  assert {
    condition     = alltrue([for service in aws_ecs_service.application : service.desired_count == 0]) && aws_ecs_service.application["payment-service"].deployment_minimum_healthy_percent == 100 && aws_ecs_service.application["payment-service"].deployment_maximum_percent == 200
    error_message = "Services start at zero and payment-service uses rolling replacement."
  }
  assert {
    condition     = one([for container in jsondecode(aws_ecs_task_definition.application["payment-service"].container_definitions) : container if container.name == "payment-service"]).memory == 1536 && length(aws_ecs_service.application["payment-service"].load_balancer) == 0 && one([for env in one([for c in jsondecode(aws_ecs_task_definition.application["payment-service"].container_definitions) : c if c.name == "payment-service"]).environment : env.value if env.name == "PAYMENT_PROVIDER_TYPE"]) == "vnpay"
    error_message = "Payment task runs only payment-service with VNPay configured and no ALB simulator attachment."
  }
  assert {
    condition     = length(aws_cloudwatch_metric_alarm.ecs_service) == 20 && alltrue([for alarm in aws_cloudwatch_metric_alarm.ecs_service : alarm.period == 60 && alarm.evaluation_periods == 2 && (alarm.metric_name == "CPUUtilization" ? alarm.threshold == 80 : alarm.threshold == 85)])
    error_message = "Each ECS service receives the approved two-period CPU80% and memory85% alarms."
  }
  assert {
    condition = !var.enable_observability && length(aws_cloudwatch_log_group.collector) == 0 && alltrue([
      for task in aws_ecs_task_definition.application : alltrue([
        for container in jsondecode(task.container_definitions) :
        !contains(["otel-sanitizer", "cwagent"], container.name) && !contains(container.command, "-javaagent:/opt/otel/aws-opentelemetry-agent.jar")
      ])
    ])
    error_message = "Application deployment with observability disabled must retain standard app containers and must not instrument or provision collectors."
  }
  assert {
    condition = (
      aws_sqs_queue.checkout_expiry.sqs_managed_sse_enabled &&
      !endswith(aws_sqs_queue.checkout_expiry.name, ".fifo") &&
      one([for env in one([for c in jsondecode(aws_ecs_task_definition.application["order-service"].container_definitions) : c if c.name == "order-service"]).environment : env.value if env.name == "ORDER_CHECKOUT_DELIVERY_ENABLED"]) == "true" &&
      one([for env in one([for c in jsondecode(aws_ecs_task_definition.application["order-service"].container_definitions) : c if c.name == "order-service"]).environment : env.value if env.name == "ORDER_CHECKOUT_DELIVERY_QUEUE_URL"]) == aws_sqs_queue.checkout_expiry.url &&
      length([for s in jsondecode(aws_iam_role_policy.task_permissions["order-service"].policy).Statement : s if s.Effect == "Allow" && contains(s.Resource, aws_sqs_queue.checkout_expiry.arn)]) == 1
    )
    error_message = "Checkout expiry must use an encrypted Standard SQS queue scoped exclusively to order-service."
  }
  assert {
    condition = (
      toset(keys(aws_appautoscaling_target.ecs)) == toset(["gateway-service", "product-service", "order-service", "identity-service", "cart-service"]) &&
      alltrue([for k, t in aws_appautoscaling_target.ecs : t.min_capacity == (k == "product-service" ? 2 : 1) && t.max_capacity <= 3]) &&
      aws_appautoscaling_policy.ecs_cpu["product-service"].target_tracking_scaling_policy_configuration[0].target_value == 50 &&
      aws_appautoscaling_policy.ecs_cpu["product-service"].target_tracking_scaling_policy_configuration[0].scale_out_cooldown == 60 &&
      alltrue([for policy in [aws_appautoscaling_policy.ecs_cpu["product-service"], aws_appautoscaling_policy.ecs_memory["product-service"], aws_appautoscaling_policy.ecs_cpu["gateway-service"], aws_appautoscaling_policy.gateway_alb_requests[0]] : policy.target_tracking_scaling_policy_configuration[0].scale_in_cooldown == 900]) &&
      aws_appautoscaling_policy.ecs_cpu["order-service"].target_tracking_scaling_policy_configuration[0].scale_out_cooldown >= 180 &&
      aws_appautoscaling_policy.ecs_cpu["identity-service"].target_tracking_scaling_policy_configuration[0].scale_out_cooldown >= 180 &&
      length(aws_appautoscaling_policy.gateway_alb_requests) == 1
    )
    error_message = "ECS auto scaling must cover only the five stateless hot-path services, exclude discovery/payment, bound max_capacity<=3, and respect slow JVM cold-start cooldowns."
  }
  assert {
    condition     = tonumber(aws_ecs_task_definition.application["gateway-service"].cpu) == 1024 && tonumber(aws_ecs_task_definition.application["gateway-service"].memory) >= 2048
    error_message = "Gateway requires 1 vCPU and at least 2 GiB on Fargate, including without collectors."
  }
  assert {
    condition = (
      tonumber(aws_ecs_task_definition.application["product-service"].cpu) == 2048 &&
      tonumber(aws_ecs_task_definition.application["product-service"].memory) == 4096 &&
      one(jsondecode(aws_ecs_task_definition.application["product-service"].container_definitions)).stopTimeout == 120 &&
      endswith(one(jsondecode(aws_ecs_task_definition.application["product-service"].container_definitions)).healthCheck.command[1], "/actuator/health/liveness || exit 1") &&
      sum([for k, task in aws_ecs_task_definition.application : tonumber(task.cpu) * try(aws_appautoscaling_target.ecs[k].max_capacity, 1) * (k == "product-service" ? 2 : 1)]) <= 30 * 1024
    )
    error_message = "Product needs startup-gated liveness, drain time and rolling headroom within the 30 vCPU quota."
  }
}
run "observability_enabled_all_services" {
  command = plan
  variables {
    enable_applications = true
    enable_observability = true
    observability_image_digests = {
      sanitizer = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
      cwagent   = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
  }
  assert {
    condition = length(aws_ecr_repository.observability) == 2 && length(aws_ecs_task_definition.application) == 10 && length(aws_cloudwatch_log_group.application_signals) == 1 && length(aws_cloudwatch_log_group.collector) == 20
    error_message = "Enabled observability provisions two collector repositories, all ten task definitions, Signals retention, and per-service collector logs."
  }
  assert {
    condition = alltrue([for key, task in aws_ecs_task_definition.application : (
      length([for c in jsondecode(task.container_definitions) : c if contains(["otel-sanitizer", "cwagent"], c.name) && !c.essential && try(length(c.portMappings), 0) == 0]) == 2 &&
      alltrue([
        for c in jsondecode(task.container_definitions) : c.name == key ? (
          contains(c.command, "-javaagent:/opt/otel/aws-opentelemetry-agent.jar") &&
          try(length(c.dependsOn), 0) == 0 &&
          one([for env in c.environment : env.value if env.name == "SPRING_PROFILES_INCLUDE"]) == "observability-json"
        ) : !contains(try(c.command, []), "-javaagent:/opt/otel/aws-opentelemetry-agent.jar")
      ])
    )])
    error_message = "Every application task must carry two nonessential loopback-only collectors, instrument only Spring app containers, and enable JSON logging."
  }
  assert {
    condition = alltrue([for key, task in aws_ecs_task_definition.application : (
      tonumber(task.memory) == local.instrumented_task_memory[key] &&
      sum([for c in jsondecode(task.container_definitions) : c.memory]) <= tonumber(task.memory) &&
      alltrue([for c in jsondecode(task.container_definitions) : c.memory == lookup(
        { "payment-simulator" = 512, "payment-service" = 1536, "finance-service" = 1536, "otel-sanitizer" = 512, "cwagent" = 512 },
        c.name, local.application_services[key].memory
      )])
    )])
    error_message = "Observability task sizing must follow the approved per-service task table while retaining app and simulator memory reservations."
  }
  assert {
    condition = alltrue([for key, policy in aws_iam_role_policy.task_permissions :
      one([for s in jsondecode(policy.policy).Statement : s.Resource
        if s.Effect == "Allow" && contains(flatten([s.Action]), "cloudwatch:PutMetricData") && !can(s.Condition)
      ]) == (key == "product-service" ? "arn:aws:cloudwatch:ap-southeast-1:123456789012:dataset/default" : null)
    ])
    error_message = "Only Product may write OTLP metrics without a namespace condition, restricted to the account's regional default dataset."
  }
  assert {
    condition = aws_ecr_repository.observability["sanitizer"].image_tag_mutability == "IMMUTABLE" && aws_ecr_repository.observability["cwagent"].image_tag_mutability == "IMMUTABLE" && alltrue([for task in aws_ecs_task_definition.application : alltrue([for container in jsondecode(task.container_definitions) : !contains(["otel-sanitizer", "cwagent"], container.name) || can(regex("@sha256:[0-9a-f]{64}$", container.image))])])
    error_message = "Collector images must be immutable digest references."
  }
}
run "reject_missing_observability_image_digests" {
  command = plan
  variables {
    enable_applications = true
    enable_observability = true
    observability_image_digests = {}
  }
  expect_failures = [var.observability_image_digests]
}
run "reject_malformed_observability_image_digest" {
  command = plan
  variables {
    enable_applications = true
    enable_observability = true
    observability_image_digests = {
      sanitizer = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
      cwagent   = "latest"
    }
  }
  expect_failures = [var.observability_image_digests]
}
run "reject_application_release_without_required_inputs" {
  command = plan
  variables {
    enable_applications       = true
    image_digests             = {}
    bootstrap_image_digest    = null
    runtime_secret_arns       = {}
    bootstrap_runtime_secret_arns = {}
    rds_ca_bundle_pem         = ""
  }
  expect_failures = [var.image_digests, var.bootstrap_image_digest, var.runtime_secret_arns, var.bootstrap_runtime_secret_arns, var.rds_ca_bundle_pem]
}
run "reject_over_budget" {
  command = plan
  variables { forecast_total_usd = 180.01 }
  expect_failures = [var.forecast_total_usd]
}
run "reject_postgres_major_change" {
  command = plan
  variables { postgres_engine_version = "17.1" }
  expect_failures = [var.postgres_engine_version]
}
run "reject_development_origin" {
  command = plan
  variables { frontend_origin = "http://localhost:5173" }
  expect_failures = [var.frontend_origin]
}
run "reject_budget_period_reversal" {
  command = plan
  variables { project_start_at = "2027-02-01T00:00:00Z" }
  expect_failures = [var.project_start_at]
}
run "ssm_access_has_no_public_edge_and_private_tunnel_paths" {
  command = plan
  variables {
    access_mode    = "ssm"
    domain_name    = null
    frontend_origin = null
    enable_applications = true
    retain_legacy_app_hosts = false
    retain_legacy_simulator_volume = false
  }
  assert {
    condition = length(aws_route53_zone.main) == 0 && length(aws_acm_certificate.edge) == 0 && length(aws_acm_certificate_validation.edge) == 0 && length(aws_lb.edge) == 0 && length(aws_lb_target_group.gateway) == 0 && length(aws_lb_listener.http) == 0 && length(aws_lb_listener.https) == 0 && length(aws_lb_listener_rule.maintenance) == 0 && length(aws_route53_record.public) == 0 && length(aws_route53_record.validation) == 0
    error_message = "SSM access must not create public DNS, ACM, ALB listeners, or target groups."
  }
  assert {
    condition = output.edge.mode == "ssm" && output.edge.alb_arn == null && output.edge.listener_arn == null && output.edge.api_origin == "https://localhost:8443" && output.edge.pay_origin == "https://localhost:8444" && output.frontend_origin == "https://localhost:8445"
    error_message = "SSM outputs must use loopback TLS origins and omit ALB identities."
  }
  assert {
    condition = toset(one(aws_s3_bucket_cors_configuration.media.cors_rule).allowed_origins) == toset(["https://localhost:8445"])
    error_message = "SSM media CORS must use the local HTTPS frontend origin, never null or a public wildcard."
  }
  assert {
    condition = length(aws_vpc_security_group_ingress_rule.public_edge) == 0 && length(aws_cloudwatch_metric_alarm.target) == 0 && length(aws_cloudwatch_metric_alarm.elb_errors) == 0 && local.task_ingress["remote_gateway"].source == "host_d" && local.task_ingress["remote_gateway"].port == 8081 && aws_vpc_security_group_ingress_rule.task["remote_gateway"].referenced_security_group_id == aws_security_group.host["d"].id && output.edge.ssm_target_instance_id == aws_instance.host["d"].id && output.edge.ssm_remote_hosts.gateway == "gateway-service.ecommerce.internal" && toset(output.edge.public_ingress_security_group_ids) == toset([aws_security_group.task["gateway-service"].id, aws_security_group.task["payment-service"].id, aws_security_group.host["d"].id]) && aws_ecs_service.application["gateway-service"].network_configuration[0].assign_public_ip
    error_message = "SSM mode must have no public ingress/ALB alarms; only Kafka D may reach gateway8081."
  }
}
run "reject_ssm_supplied_domain" {
  command = plan
  variables {
    access_mode     = "ssm"
    domain_name     = "owned.example"
    frontend_origin = null
  }
  expect_failures = [var.domain_name]
}
run "reject_ssm_supplied_frontend_origin" {
  command = plan
  variables {
    access_mode     = "ssm"
    domain_name     = null
    frontend_origin = "https://shop.example.test"
  }
  expect_failures = [var.frontend_origin]
}
run "cloudfront_private_api_edge_contract" {
  command = plan
  variables {
    access_mode     = jsondecode(file("cloudfront.tfvars.json")).access_mode
    domain_name     = jsondecode(file("cloudfront.tfvars.json")).domain_name
    frontend_origin = jsondecode(file("cloudfront.tfvars.json")).frontend_origin
    enable_applications = true
    retain_legacy_app_hosts = false
    retain_legacy_simulator_volume = false
  }
  assert {
    condition = (
      length(aws_cloudfront_distribution.edge[0].origin) == 2 &&
      one([for origin in aws_cloudfront_distribution.edge[0].origin : one(origin.vpc_origin_config).vpc_origin_id if origin.origin_id == "private-alb"]) == aws_cloudfront_vpc_origin.edge[0].id &&
      one(aws_cloudfront_distribution.edge[0].viewer_certificate).cloudfront_default_certificate &&
      toset([for behavior in aws_cloudfront_distribution.edge[0].ordered_cache_behavior : behavior.path_pattern if behavior.target_origin_id == "private-alb"]) == toset(["/api/*"]) &&
      alltrue([for behavior in aws_cloudfront_distribution.edge[0].ordered_cache_behavior :
        behavior.viewer_protocol_policy == "redirect-to-https" && (
          behavior.target_origin_id == "private-alb" ? (
            behavior.allowed_methods == toset(["DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT"]) &&
            behavior.cache_policy_id == "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" &&
            behavior.origin_request_policy_id == "b689b0a8-53d0-40ab-baf2-68738e2966ac"
          ) : behavior.path_pattern == "/assets/*" && behavior.cache_policy_id == "658327ea-f89d-4fab-a63d-7e88639e58f6"
        )
      ]) &&
      toset([for response in aws_cloudfront_distribution.edge[0].custom_error_response : response.error_code]) == toset([400, 403, 404, 405, 414, 500, 501, 502, 503, 504]) &&
      alltrue([for response in aws_cloudfront_distribution.edge[0].custom_error_response : response.error_caching_min_ttl == 0 && response.response_page_path == null])
    )
    error_message = "API and payment must retain private, uncached HTTPS routing without SPA error substitution."
  }
  assert {
    condition = (
      one(aws_cloudfront_distribution.edge[0].default_cache_behavior).target_origin_id == "frontend" &&
      one(aws_cloudfront_distribution.edge[0].default_cache_behavior).viewer_protocol_policy == "redirect-to-https" &&
      one(aws_cloudfront_distribution.edge[0].default_cache_behavior).allowed_methods == toset(["GET", "HEAD"]) &&
      one(aws_cloudfront_distribution.edge[0].default_cache_behavior).cache_policy_id == "4135ea2d-6df8-44a3-9df3-4b5a84be39ad" &&
      one([for origin in aws_cloudfront_distribution.edge[0].origin : origin.origin_access_control_id if origin.origin_id == "frontend"]) == aws_cloudfront_origin_access_control.frontend[0].id &&
      aws_cloudfront_origin_access_control.frontend[0].signing_behavior == "always" &&
      aws_s3_bucket_public_access_block.frontend[0].block_public_policy &&
      aws_s3_bucket_public_access_block.frontend[0].restrict_public_buckets &&
      jsondecode(aws_s3_bucket_policy.frontend[0].policy).Statement[1].Condition.StringEquals["AWS:SourceArn"] == aws_cloudfront_distribution.edge[0].arn
    )
    error_message = "Serve the SPA read-only over HTTPS through signed requests to a distribution-scoped private bucket."
  }
  assert {
    condition = (
      jsondecode(aws_iam_role.frontend_publisher[0].assume_role_policy).Statement[0].Condition.StringEquals == {
        "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
        "token.actions.githubusercontent.com:sub" = "repo:quanpm2008@160835434/ecommerce-frontend@1434586768:ref:refs/heads/main"
      } &&
      toset(flatten([for statement in jsondecode(aws_iam_role_policy.frontend_publisher[0].policy).Statement : statement.Action])) == toset(["s3:ListBucket", "s3:PutObject", "cloudfront:CreateInvalidation", "cloudfront:GetInvalidation"])
    )
    error_message = "Only frontend main may publish objects and invalidate the distribution, without delete permissions."
  }
  assert {
    condition = aws_lb.edge[0].internal && length(aws_route53_zone.main) == 0 && length(aws_acm_certificate.edge) == 0 && length(aws_acm_certificate_validation.edge) == 0 && length(aws_route53_record.public) == 0 && length(aws_route53_record.validation) == 0 && length(aws_vpc_security_group_ingress_rule.public_edge) == 0 && length(aws_vpc_security_group_ingress_rule.cloudfront_edge) == 1 && aws_vpc_security_group_ingress_rule.cloudfront_edge[0].prefix_list_id == data.aws_ec2_managed_prefix_list.cloudfront_origin_facing[0].id && aws_vpc_security_group_ingress_rule.cloudfront_edge[0].from_port == 80
    error_message = "CloudFront origin must be a private ALB without DNS/cert resources or public ingress, permitting only prefix-list HTTP."
  }
  assert {
    condition = aws_lb_listener_rule.cloudfront_maintenance[0].priority == 1 && aws_lb_listener_rule.cloudfront_api[0].priority > 1 && length(aws_ecs_service.application) == 10 && aws_ecs_service.application["gateway-service"].task_definition == aws_ecs_task_definition.application["gateway-service"].arn && aws_ecs_service.application["payment-service"].task_definition == aws_ecs_task_definition.application["payment-service"].arn && one(aws_ecs_service.application["gateway-service"].load_balancer).target_group_arn == aws_lb_target_group.gateway[0].arn && length(aws_ecs_service.application["payment-service"].load_balancer) == 0 && aws_ecs_service.application["gateway-service"].network_configuration[0].assign_public_ip && !contains(keys(local.task_ingress), "remote_gateway") && length(toset([for role in aws_iam_role.task : role.name])) == 10
    error_message = "CloudFront keeps maintenance first, attaches only gateway target to matching task, and uses isolated task roles."
  }
  assert {
    condition = toset([for key, flow in local.task_ingress : key if flow.source == "alb"]) == toset(["alb_gateway"]) && aws_vpc_security_group_egress_rule.task["alb_gateway"].from_port == 8081 && aws_vpc_security_group_egress_rule.task["alb_gateway"].referenced_security_group_id == aws_security_group.task["gateway-service"].id
    error_message = "The private ALB has no broad egress and can reach only the exact gateway task port."
  }
  assert {
    condition = output.edge.alb_scheme == "internal" && output.edge.listener_port == 80 && output.edge.alb_arn == aws_lb.edge[0].arn && output.edge.listener_arn == aws_lb_listener.http[0].arn && output.edge.alb_security_group_id == aws_security_group.alb.id && output.edge.gateway_target_group_arn == aws_lb_target_group.gateway[0].arn && output.edge.simulator_target_group_arn == null && output.edge.api_origin == "https://${aws_cloudfront_distribution.edge[0].domain_name}" && output.edge.pay_origin == output.edge.api_origin && toset(output.edge.trusted_cidrs) == toset([for subnet in aws_subnet.database : subnet.cidr_block]) && output.edge.cloudfront_distribution_id == aws_cloudfront_distribution.edge[0].id && output.edge.vpc_origin_id == aws_cloudfront_vpc_origin.edge[0].id && length(output.edge.public_ingress_security_group_ids) == 0
    error_message = "CloudFront outputs must expose its HTTPS domain, private ALB listener identity, origin identity and accurate trusted subnet CIDRs."
  }
  assert {
    condition = local.observability_probe_enabled && length(aws_cloudwatch_metric_alarm.target) == 4 && length(aws_cloudwatch_composite_alarm.target_serving) == 4 && length(aws_cloudwatch_composite_alarm.elb_errors_serving) == 1 && length(aws_cloudwatch_metric_alarm.api_gateway_errors) == 0
    error_message = "CloudFront mode must retain ALB target health paging gated by expected-up, without API Gateway alarms."
  }
}
run "cloudfront_before_first_upload" {
  command = plan
  variables {
    access_mode     = "cloudfront"
    domain_name     = null
    frontend_origin = null
    serve_frontend  = false
  }
  assert {
    condition = (
      length(aws_s3_bucket.frontend) == 1 &&
      length(aws_cloudfront_distribution.edge[0].origin) == 1 &&
      one(aws_cloudfront_distribution.edge[0].default_cache_behavior).target_origin_id == "private-alb" &&
      length(aws_cloudfront_distribution.edge[0].ordered_cache_behavior) == 0
    )
    error_message = "Pre-upload and rollback must preserve the private API-only distribution and frontend bucket."
  }
}
run "reject_cloudfront_custom_domain_inputs" {
  command = plan
  variables {
    access_mode = "cloudfront"
    domain_name = "owned.example"
    frontend_origin = "http://localhost:5173"
  }
  expect_failures = [var.domain_name, var.frontend_origin]
}
run "api_gateway_private_edge_contract" {
  command = plan
  variables {
    access_mode             = "api_gateway"
    domain_name             = null
    frontend_origin         = null
    enable_applications     = true
    retain_legacy_app_hosts = false
    retain_legacy_simulator_volume = false
  }
  assert {
    condition = length(aws_apigatewayv2_api.edge) == 1 && length(aws_apigatewayv2_vpc_link.edge) == 1 && length(aws_apigatewayv2_integration.edge) == 1 && length(aws_apigatewayv2_stage.edge) == 1 && length(aws_apigatewayv2_route.edge) == 1 && length(aws_cloudfront_distribution.edge) == 0 && length(aws_cloudfront_vpc_origin.edge) == 0
    error_message = "API Gateway mode creates one HTTP API/VPC link/integration/default stage and one API route, never CloudFront."
  }
  assert {
    condition = aws_apigatewayv2_api.edge[0].protocol_type == "HTTP" && aws_apigatewayv2_integration.edge[0].integration_type == "HTTP_PROXY" && aws_apigatewayv2_integration.edge[0].integration_method == "ANY" && aws_apigatewayv2_integration.edge[0].connection_type == "VPC_LINK" && aws_apigatewayv2_integration.edge[0].integration_uri == aws_lb_listener.http[0].arn && aws_apigatewayv2_integration.edge[0].payload_format_version == "1.0" && aws_apigatewayv2_integration.edge[0].timeout_milliseconds == 30000 && aws_apigatewayv2_integration.edge[0].request_parameters["overwrite:header.X-Ecommerce-Client-Ip"] == "$context.identity.sourceIp" && aws_apigatewayv2_integration.edge[0].request_parameters["overwrite:path"] == "$request.path"
    error_message = "HTTP_PROXY must reach only the listener by VPC Link, strip stage path, and overwrite the dedicated trusted source-IP header."
  }
  assert {
    condition = toset(keys(local.api_gateway_routes)) == toset(["ANY /api/v1/{proxy+}"]) && alltrue([for route in aws_apigatewayv2_route.edge : route.target == "integrations/${aws_apigatewayv2_integration.edge[0].id}"]) && aws_apigatewayv2_stage.edge[0].name == "$default" && aws_apigatewayv2_stage.edge[0].auto_deploy && !contains(keys(local.api_gateway_routes), "ANY /{proxy+}") && !contains(keys(local.api_gateway_routes), "GET /actuator/health")
    error_message = "Only the API proxy route is public; health, simulator control and internal paths remain un-routed."
  }
  assert {
    condition = aws_lb.edge[0].internal && toset(aws_apigatewayv2_vpc_link.edge[0].subnet_ids) == toset([for subnet in aws_subnet.database : subnet.id]) && aws_vpc_security_group_egress_rule.api_gateway_alb[0].referenced_security_group_id == aws_security_group.alb.id && aws_vpc_security_group_egress_rule.api_gateway_alb[0].from_port == 80 && aws_vpc_security_group_ingress_rule.api_gateway_alb[0].referenced_security_group_id == aws_security_group.api_gateway_vpc_link[0].id && aws_vpc_security_group_ingress_rule.api_gateway_alb[0].from_port == 80 && length(aws_vpc_security_group_ingress_rule.public_edge) == 0 && length(aws_vpc_security_group_ingress_rule.cloudfront_edge) == 0
    error_message = "API Gateway VPC Link uses private subnets and the only ALB ingress is its SG on HTTP80; no public or CloudFront ingress exists."
  }
  assert {
    condition = toset([for key, flow in local.task_ingress : key if flow.source == "alb"]) == toset(["alb_gateway"]) && aws_vpc_security_group_ingress_rule.task["alb_gateway"].referenced_security_group_id == aws_security_group.alb.id && aws_vpc_security_group_egress_rule.task["alb_gateway"].from_port == 8081
    error_message = "Only ALB may reach Gateway8081."
  }
  assert {
    condition = output.edge.api_gateway_id == aws_apigatewayv2_api.edge[0].id && output.edge.api_gateway_endpoint == aws_apigatewayv2_api.edge[0].api_endpoint && can(regex("^https://[a-z0-9]+\\.execute-api\\.ap-southeast-1\\.amazonaws\\.com$", output.edge.api_gateway_endpoint)) && output.edge.api_gateway_vpc_link_id == aws_apigatewayv2_vpc_link.edge[0].id && output.edge.api_gateway_integration_id == aws_apigatewayv2_integration.edge[0].id && output.edge.api_gateway_stage_name == "$default" && output.edge.api_gateway_vpc_link_security_group_id == aws_security_group.api_gateway_vpc_link[0].id && output.edge.api_origin == output.edge.api_gateway_endpoint && output.edge.pay_origin == output.edge.api_gateway_endpoint && output.edge.alb_scheme == "internal" && output.edge.listener_port == 80 && output.edge.certificate_arn == null && toset(output.edge.trusted_cidrs) == toset([for subnet in aws_subnet.database : subnet.cidr_block])
    error_message = "API mode outputs must report endpoint, private ALB and VPC Link identities, no certificate, and private trusted CIDRs."
  }
  assert {
    condition = length(aws_route53_zone.main) == 0 && length(aws_acm_certificate.edge) == 0 && aws_ecs_service.application["gateway-service"].task_definition == aws_ecs_task_definition.application["gateway-service"].arn && one(aws_ecs_service.application["gateway-service"].load_balancer).target_group_arn == aws_lb_target_group.gateway[0].arn && length(aws_ecs_service.application["payment-service"].load_balancer) == 0
    error_message = "API mode keeps matching ECS target attachments and does not create public DNS or certificates."
  }
  assert {
    condition = local.observability_probe_enabled && length(aws_cloudwatch_metric_alarm.api_gateway_errors) == 1 && length(aws_cloudwatch_composite_alarm.api_gateway_errors_serving) == 1 && aws_cloudwatch_composite_alarm.api_gateway_errors_serving[0].alarm_rule == "ALARM(\"${local.name}-api-gateway-5xx\") AND ALARM(\"${local.name}-expected-up\")"
    error_message = "API Gateway 5xx paging must be enabled only in API mode and composite-gated by expected-up."
  }
}
run "reject_api_gateway_domain_input" {
  command = plan
  variables {
    access_mode = "api_gateway"
    domain_name = "owned.example"
    frontend_origin = null
  }
  expect_failures = [var.domain_name]
}
run "reject_api_gateway_frontend_input" {
  command = plan
  variables {
    access_mode = "api_gateway"
    domain_name = null
    frontend_origin = "https://shop.example.test"
  }
  expect_failures = [var.frontend_origin]
}
