mock_provider "aws" {
  override_during = plan
  mock_data "aws_availability_zones" { defaults = { names = ["ap-southeast-1a", "ap-southeast-1b"] } }
  mock_data "aws_ami" { defaults = { id = "ami-0123456789abcdef0" } }
  mock_data "aws_rds_engine_version" { defaults = { version = "16.6" } }
  mock_resource "aws_sns_topic" { defaults = { arn = "arn:aws:sns:ap-southeast-1:123456789012:operations" } }
  mock_resource "aws_s3_bucket" { defaults = { arn = "arn:aws:s3:::mock-bucket" } }
  mock_resource "aws_security_group" { defaults = { id = "sg-00000000000000001" } }
  mock_resource "aws_ecr_repository" { defaults = { arn = "arn:aws:ecr:ap-southeast-1:123456789012:repository/mock" } }
  mock_resource "aws_ebs_volume" { defaults = { id = "vol-0123456789abcdef0" } }
  mock_resource "aws_lb" {
    defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:loadbalancer/app/edge/1234567890123456", arn_suffix = "app/edge/1234567890123456", zone_id = "Z1234567890", dns_name = "edge.ap-southeast-1.elb.amazonaws.com" }
  }
  mock_resource "aws_lb_listener" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:listener/app/edge/1234567890123456/1234567890123456" } }
  mock_resource "aws_lb_target_group" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-southeast-1:123456789012:targetgroup/mock/1234567890123456", arn_suffix = "targetgroup/mock/1234567890123456" } }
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
}
run "approved_private_topology" {
  command = plan
  assert {
    condition     = length(aws_instance.host) == 4 && alltrue([for host in aws_instance.host : host.metadata_options[0].http_tokens == "required" && host.credit_specification[0].cpu_credits == "standard" && one(host.root_block_device).encrypted && !host.associate_public_ip_address])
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
    condition     = aws_lb.edge.ip_address_type == "ipv4" && !aws_lb.edge.internal && aws_lb.edge.preserve_host_header && !aws_lb.edge.enable_xff_client_port && aws_lb.edge.xff_header_processing_mode == "append" && !one(aws_lb.edge.access_logs).enabled
    error_message = "ALB trust contract: append final XFF, no client port, preserve Host; token-bearing access logs must stay disabled."
  }
  assert {
    condition     = aws_lb_listener.http.default_action[0].type == "fixed-response" && aws_lb_listener.http.default_action[0].fixed_response[0].status_code == "404" && aws_lb_listener.https.default_action[0].type == "fixed-response" && aws_lb_listener.https.default_action[0].fixed_response[0].status_code == "404"
    error_message = "No default forward/redirect: unknown HTTP/HTTPS hosts must remain404."
  }
  assert {
    condition     = aws_lb_listener_rule.maintenance.priority < min(aws_lb_listener_rule.api.priority, aws_lb_listener_rule.pay_get.priority, aws_lb_listener_rule.pay_post.priority) && aws_lb_listener_rule.maintenance.action[0].fixed_response[0].status_code == "503" && aws_lb_listener_rule.api.action[0].type == "forward" && aws_lb_listener_rule.pay_get.action[0].type == "forward" && aws_lb_listener_rule.pay_post.action[0].type == "forward"
    error_message = "Maintenance503 must precede serving forwards; both TGs must remain attached to forwarding rules even during maintenance."
  }
  assert {
    condition     = one([for condition in aws_lb_listener_rule.api.condition : condition.path_pattern if length(condition.path_pattern) > 0])[0].values == toset(["/api/v1/*"]) && one([for condition in aws_lb_listener_rule.pay_get.condition : condition.http_request_method if length(condition.http_request_method) > 0])[0].values == toset(["GET"]) && one([for condition in aws_lb_listener_rule.pay_post.condition : condition.http_request_method if length(condition.http_request_method) > 0])[0].values == toset(["POST"]) && one([for condition in aws_lb_listener_rule.pay_get.condition : condition.path_pattern if length(condition.path_pattern) > 0])[0].regex_values == toset(["^/pay/[^/]+$"]) && one([for condition in aws_lb_listener_rule.pay_post.condition : condition.path_pattern if length(condition.path_pattern) > 0])[0].regex_values == toset(["^/pay/[^/]+/confirm$"])
    error_message = "Public API path and exact pay method/segment boundaries must not expose health, internal or simulator control paths."
  }
  assert {
    condition     = aws_lb_target_group.gateway.load_balancing_cross_zone_enabled == "true" && aws_lb_target_group.simulator.load_balancing_cross_zone_enabled == "true" && aws_lb_target_group.gateway.health_check[0].path == "/actuator/health" && aws_lb_target_group.simulator.health_check[0].path == "/__sim/health"
    error_message = "Keep cross-zone routing and private health checks for both one-replica targets."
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
}
run "reject_over_budget" {
  command = plan
  variables { forecast_total_usd = 151 }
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
