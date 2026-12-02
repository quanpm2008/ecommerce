output "region" { value = local.region }
output "hosts" {
  value = { for key, host in aws_instance.host : key => { instance_id = host.id, private_ip = local.hosts[key].private_ip, public_ip = aws_eip.host[key].public_ip, instance_profile = aws_iam_instance_profile.host[key].name } }
}
output "data_volumes" {
  value = { for key, volume in aws_ebs_volume.data : key => { id = volume.id, mount = local.data_disks[key].mount } }
}
output "media_bucket" { value = aws_s3_bucket.media.id }
output "artifacts_bucket" { value = aws_s3_bucket.artifacts.id }
output "image_repositories" { value = { for service, repo in aws_ecr_repository.service : service => repo.repository_url } }
output "rds" {
  value = { identifier = aws_db_instance.main.identifier, host = aws_db_instance.main.address, port = 5432, database = "ecommerce", master_secret_arn = aws_db_instance.main.master_user_secret[0].secret_arn, engine_version = var.postgres_engine_version }
}
output "edge" {
  value = {
    alb_arn                    = aws_lb.edge.arn
    listener_arn               = aws_lb_listener.https.arn
    maintenance_rule_arn       = aws_lb_listener_rule.maintenance.arn
    maintenance_priority       = 1
    gateway_target_group_arn   = aws_lb_target_group.gateway.arn
    simulator_target_group_arn = aws_lb_target_group.simulator.arn
    api_origin                 = "https://api.${var.domain_name}"
    pay_origin                 = "https://pay.${var.domain_name}"
    trusted_cidrs              = [for subnet in aws_subnet.public : subnet.cidr_block]
    certificate_arn            = aws_acm_certificate.edge.arn
  }
}
output "dns_name_servers" { value = aws_route53_zone.main.name_servers }
output "operations_topic_arn" { value = aws_sns_topic.operations.arn }
output "project_end_at" { value = var.project_end_at }
output "forecast_total_usd" { value = var.forecast_total_usd }
