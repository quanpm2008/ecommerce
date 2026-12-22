
output "access_mode" { value = var.access_mode }
output "region" { value = local.region }
output "aws_account_id" { value = var.aws_account_id }
output "project_start_at" { value = var.project_start_at }
output "domain_name" { value = var.domain_name }
output "frontend_origin" { value = local.frontend_origin }
output "image_release" { value = var.image_release }
output "image_digests" { value = var.image_digests }
output "bootstrap_image_digest" { value = var.bootstrap_image_digest }
output "rds_ca_bundle_base64" { value = base64encode(var.rds_ca_bundle_pem) }
output "hosts" {
  value = { for key, host in aws_instance.host : key => { instance_id = host.id, private_ip = local.hosts[key].private_ip, public_ip = aws_eip.host[key].public_ip, instance_profile = aws_iam_instance_profile.host[key].name } }
}
output "data_volumes" {
  value = { for key, volume in aws_ebs_volume.data : key => { id = volume.id, mount = local.data_disks[key].mount } }
}
output "media_bucket" { value = aws_s3_bucket.media.id }
output "artifacts_bucket" { value = aws_s3_bucket.artifacts.id }
output "image_repositories" { value = { for service, repo in aws_ecr_repository.service : service => repo.repository_url } }
output "bootstrap_repository" { value = aws_ecr_repository.bootstrap.repository_url }
output "rds" {
  value = { identifier = aws_db_instance.main.identifier, host = aws_db_instance.main.address, port = 5432, database = "ecommerce", master_secret_arn = aws_db_instance.main.master_user_secret[0].secret_arn, engine_version = var.postgres_engine_version }
}
output "edge" {
  value = {
    mode = var.access_mode
    alb_arn = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? aws_lb.edge[0].arn : null
    listener_arn = var.access_mode == "public" ? aws_lb_listener.https[0].arn : contains(["cloudfront", "api_gateway"], var.access_mode) ? aws_lb_listener.http[0].arn : null
    maintenance_rule_arn = var.access_mode == "public" ? aws_lb_listener_rule.maintenance[0].arn : contains(["cloudfront", "api_gateway"], var.access_mode) ? aws_lb_listener_rule.cloudfront_maintenance[0].arn : null
    maintenance_priority = 1
    gateway_target_group_arn = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? aws_lb_target_group.gateway[0].arn : null
    simulator_target_group_arn = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? aws_lb_target_group.simulator[0].arn : null
    api_origin = local.api_origin
    pay_origin = local.pay_origin
    trusted_cidrs = var.access_mode == "public" ? [for subnet in aws_subnet.public : subnet.cidr_block] : contains(["cloudfront", "api_gateway"], var.access_mode) ? [for subnet in aws_subnet.database : subnet.cidr_block] : []
    certificate_arn = var.access_mode == "public" ? aws_acm_certificate.edge[0].arn : null
    cloudfront_distribution_id = var.access_mode == "cloudfront" ? aws_cloudfront_distribution.edge[0].id : null
    cloudfront_domain_name = var.access_mode == "cloudfront" ? aws_cloudfront_distribution.edge[0].domain_name : null
    vpc_origin_id = var.access_mode == "cloudfront" ? aws_cloudfront_vpc_origin.edge[0].id : null
    api_gateway_id = var.access_mode == "api_gateway" ? aws_apigatewayv2_api.edge[0].id : null
    api_gateway_endpoint = var.access_mode == "api_gateway" ? aws_apigatewayv2_api.edge[0].api_endpoint : null
    api_gateway_vpc_link_id = var.access_mode == "api_gateway" ? aws_apigatewayv2_vpc_link.edge[0].id : null
    api_gateway_integration_id = var.access_mode == "api_gateway" ? aws_apigatewayv2_integration.edge[0].id : null
    api_gateway_stage_name = var.access_mode == "api_gateway" ? aws_apigatewayv2_stage.edge[0].name : null
    api_gateway_vpc_link_security_group_id = var.access_mode == "api_gateway" ? aws_security_group.api_gateway_vpc_link[0].id : null
    alb_security_group_id = contains(["cloudfront", "api_gateway"], var.access_mode) ? aws_security_group.alb.id : null
    alb_scheme = contains(["cloudfront", "api_gateway"], var.access_mode) ? "internal" : var.access_mode == "public" ? "internet-facing" : null
    listener_port = contains(["cloudfront", "api_gateway"], var.access_mode) ? 80 : var.access_mode == "public" ? 443 : null
    vpc_id = aws_vpc.main.id
    public_ingress_security_group_ids = contains(["cloudfront", "api_gateway"], var.access_mode) ? [] : [aws_security_group.task["gateway-service"].id, aws_security_group.task["payment-service"].id, aws_security_group.host["d"].id]
    ssm_target_instance_id = aws_instance.host["d"].id
    ssm_remote_hosts = { gateway = "gateway-service.ecommerce.internal", simulator = "payment-service.ecommerce.internal" }
  }
}
output "dns_name_servers" { value = var.access_mode == "public" ? aws_route53_zone.main[0].name_servers : null }
output "operations_topic_arn" { value = aws_sns_topic.operations.arn }
output "project_end_at" { value = var.project_end_at }
output "forecast_total_usd" { value = var.forecast_total_usd }
output "runtime_secret_arns" { value = var.runtime_secret_arns }
output "bootstrap_runtime_secret_arns" { value = var.bootstrap_runtime_secret_arns }
output "enable_applications" { value = var.enable_applications }
output "log_groups" { value = merge({ for key, group in aws_cloudwatch_log_group.service : key => group.name }, { bootstrap = aws_cloudwatch_log_group.bootstrap.name }) }
output "ecs" {
  value = {
    cluster_arn = aws_ecs_cluster.main.arn
    service_names = { for key, service in aws_ecs_service.application : key => service.name }
    task_definition_arns = { for key, task in aws_ecs_task_definition.application : key => task.arn }
    bootstrap_task_definition_arn = try(aws_ecs_task_definition.bootstrap[0].arn, null)
    subnet_ids = [for subnet in aws_subnet.public : subnet.id]
    security_group_ids = { for key, group in aws_security_group.task : key => group.id }
    bootstrap_security_group_id = aws_security_group.bootstrap.id
  }
}

output "observability" {
  value = {
    enabled                    = var.enable_observability
    probe_enabled              = local.observability_probe_enabled
    dashboard_name             = aws_cloudwatch_dashboard.operations.dashboard_name
    expectation_parameter_name = try(aws_ssm_parameter.observability_expectation[0].name, null)
    probe_function_name        = try(aws_lambda_function.observability_probe[0].function_name, null)
    alarm_names                = local.observability_alarm_names
    image_repositories         = { for kind, repo in aws_ecr_repository.observability : kind => repo.repository_url }
    image_digests              = var.observability_image_digests
  }
}