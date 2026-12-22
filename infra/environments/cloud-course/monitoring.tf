resource "aws_sns_topic" "operations" { name = "${local.name}-operations" }
resource "aws_sns_topic_subscription" "email" {
  topic_arn = aws_sns_topic.operations.arn
  protocol  = "email"
  endpoint  = var.contact_email
}
resource "aws_sns_topic_policy" "publish" {
  arn = aws_sns_topic.operations.arn
  policy = jsonencode({ Version = "2012-10-17", Statement = [{
    Effect = "Allow", Principal = { Service = ["cloudwatch.amazonaws.com", "budgets.amazonaws.com"] }, Action = "SNS:Publish", Resource = aws_sns_topic.operations.arn, Condition = { StringEquals = { "aws:SourceAccount" = var.aws_account_id } }
  }] })
}
resource "aws_budgets_budget" "project" {
  name              = local.name
  budget_type       = "COST"
  limit_amount      = "200"
  limit_unit        = "USD"
  time_unit         = "CUSTOM"
  time_period_start = replace(substr(var.project_start_at, 0, 16), "T", "_")
  time_period_end   = replace(substr(var.project_end_at, 0, 16), "T", "_")
  cost_types {
    include_credit       = false
    include_refund       = false
    include_tax          = true
    include_support      = true
    include_subscription = true
    use_blended          = false
  }
  dynamic "notification" {
    for_each = toset([50, 75, 90, 100])
    content {
      comparison_operator       = "GREATER_THAN"
      threshold                 = notification.value
      threshold_type            = "PERCENTAGE"
      notification_type         = "ACTUAL"
      subscriber_sns_topic_arns = [aws_sns_topic.operations.arn]
    }
  }
  notification {
    comparison_operator       = "GREATER_THAN"
    threshold                 = 100
    threshold_type            = "PERCENTAGE"
    notification_type         = "FORECASTED"
    subscriber_sns_topic_arns = [aws_sns_topic.operations.arn]
  }
  depends_on = [aws_sns_topic_policy.publish]
}
resource "aws_cloudwatch_log_group" "service" {
  for_each          = local.services
  name              = "/ecommerce/cloud-course/${each.value}"
  retention_in_days = 7
}
locals {
  cloudwatch_config = {
    agent = { metrics_collection_interval = 60 }
    metrics = {
      namespace         = "CWAgent"
      append_dimensions = { InstanceId = "$${aws:InstanceId}" }
      metrics_collected = {
        mem  = { measurement = ["mem_used_percent"] }
        disk = { measurement = ["used_percent"], resources = ["/", "/srv/ecommerce/simulator", "/srv/ecommerce/kafka"], ignore_file_system_types = ["sysfs", "devtmpfs", "tmpfs", "overlay", "squashfs"], drop_device = true }
      }
    }
  }
  host_alarm_definitions = {
    status  = { namespace = "AWS/EC2", metric = "StatusCheckFailed", statistic = "Maximum", threshold = 0, operator = "GreaterThanThreshold", period = 60 }
    credits = { namespace = "AWS/EC2", metric = "CPUCreditBalance", statistic = "Minimum", threshold = 24, operator = "LessThanThreshold", period = 300 }
    memory  = { namespace = "CWAgent", metric = "mem_used_percent", statistic = "Maximum", threshold = 85, operator = "GreaterThanThreshold", period = 60 }
  }
  host_alarms = { for pair in setproduct(keys(local.hosts), keys(local.host_alarm_definitions)) : "${pair[0]}-${pair[1]}" => merge(local.host_alarm_definitions[pair[1]], { host = pair[0] }) }
  disk_alarms = merge({ for host in keys(local.hosts) : "${host}-root" => { host = host, path = "/" } }, { for host, disk in local.data_disks : "${host}-data" => { host = host, path = disk.mount } })
  database_alarms = {
    connections = { metric = "DatabaseConnections", statistic = "Maximum", threshold = 40, operator = "GreaterThanThreshold" }
    memory      = { metric = "FreeableMemory", statistic = "Minimum", threshold = 268435456, operator = "LessThanThreshold" }
    storage     = { metric = "FreeStorageSpace", statistic = "Minimum", threshold = 4294967296, operator = "LessThanThreshold" }
  }
  target_alarms = {
    unhealthy = { metric = "UnHealthyHostCount", statistic = "Maximum", threshold = 0, operator = "GreaterThanThreshold" }
    healthy   = { metric = "HealthyHostCount", statistic = "Minimum", threshold = 1, operator = "LessThanThreshold" }
    latency   = { metric = "TargetResponseTime", statistic = "Average", threshold = 2, operator = "GreaterThanThreshold" }
    errors    = { metric = "HTTPCode_Target_5XX_Count", statistic = "Sum", threshold = 5, operator = "GreaterThanThreshold" }
  }
  targets = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? { gateway = aws_lb_target_group.gateway[0].arn_suffix, simulator = aws_lb_target_group.simulator[0].arn_suffix } : {}
  target_metric_alarms = { for pair in setproduct(keys(local.targets), keys(local.target_alarms)) : "${pair[0]}-${pair[1]}" => merge(local.target_alarms[pair[1]], { target = pair[0] }) }
  public_edge_enabled = contains(["public", "cloudfront", "api_gateway"], var.access_mode)
}
resource "aws_cloudwatch_metric_alarm" "host" {
  for_each            = local.host_alarms
  alarm_name          = "${local.name}-${each.key}"
  namespace           = each.value.namespace
  metric_name         = each.value.metric
  statistic           = each.value.statistic
  comparison_operator = each.value.operator
  threshold           = each.value.threshold
  period              = each.value.period
  evaluation_periods  = 2
  dimensions          = { InstanceId = aws_instance.host[each.value.host].id }
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.operations.arn]
}
resource "aws_cloudwatch_metric_alarm" "disk" {
  for_each            = local.disk_alarms
  alarm_name          = "${local.name}-${each.key}-disk"
  namespace           = "CWAgent"
  metric_name         = "disk_used_percent"
  statistic           = "Maximum"
  comparison_operator = "GreaterThanThreshold"
  threshold           = 80
  period              = 60
  evaluation_periods  = 2
  dimensions          = { InstanceId = aws_instance.host[each.value.host].id, path = each.value.path, fstype = "ext4" }
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.operations.arn]
}
resource "aws_cloudwatch_metric_alarm" "database" {
  for_each            = local.database_alarms
  alarm_name          = "${local.name}-rds-${each.key}"
  namespace           = "AWS/RDS"
  metric_name         = each.value.metric
  statistic           = each.value.statistic
  comparison_operator = each.value.operator
  threshold           = each.value.threshold
  period              = 60
  evaluation_periods  = 2
  dimensions          = { DBInstanceIdentifier = aws_db_instance.main.identifier }
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.operations.arn]
}
resource "aws_cloudwatch_metric_alarm" "target" {
  for_each            = local.target_metric_alarms
  alarm_name          = "${local.name}-${each.key}"
  namespace           = "AWS/ApplicationELB"
  metric_name         = each.value.metric
  statistic           = each.value.statistic
  comparison_operator = each.value.operator
  threshold           = each.value.threshold
  period              = 60
  evaluation_periods  = 2
  dimensions          = { LoadBalancer = aws_lb.edge[0].arn_suffix, TargetGroup = local.targets[each.value.target] }
  treat_missing_data  = "notBreaching"
}
resource "aws_cloudwatch_composite_alarm" "target_serving" {
  for_each          = local.target_metric_alarms
  alarm_name        = "${local.name}-${each.key}-serving"
  alarm_description = "Serving alarm gated by the expected-up probe"
  alarm_actions     = [aws_sns_topic.operations.arn]
  alarm_rule        = "ALARM(${jsonencode(aws_cloudwatch_metric_alarm.target[each.key].alarm_name)}) AND ALARM(${jsonencode(aws_cloudwatch_metric_alarm.expected_up[0].alarm_name)})"
}
resource "aws_cloudwatch_metric_alarm" "elb_errors" {
  count               = local.public_edge_enabled ? 1 : 0
  alarm_name          = "${local.name}-elb-5xx"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HTTPCode_ELB_5XX_Count"
  statistic           = "Sum"
  comparison_operator = "GreaterThanThreshold"
  threshold           = 5
  period              = 60
  evaluation_periods  = 2
  dimensions          = { LoadBalancer = aws_lb.edge[0].arn_suffix }
  treat_missing_data  = "notBreaching"
}
resource "aws_cloudwatch_composite_alarm" "elb_errors_serving" {
  count        = local.public_edge_enabled ? 1 : 0
  alarm_name   = "${local.name}-elb-5xx-serving"
  alarm_actions = [aws_sns_topic.operations.arn]
  alarm_rule   = "ALARM(${jsonencode(aws_cloudwatch_metric_alarm.elb_errors[0].alarm_name)}) AND ALARM(${jsonencode(aws_cloudwatch_metric_alarm.expected_up[0].alarm_name)})"
}
resource "aws_cloudwatch_metric_alarm" "expected_up" {
  count = local.public_edge_enabled ? 1 : 0
  alarm_name = "${local.name}-expected-up"
  namespace = "Ecommerce/Operations"
  metric_name = "ExpectedUp"
  statistic = "Maximum"
  comparison_operator = "GreaterThanThreshold"
  threshold = 0
  period = 60
  evaluation_periods = 1
  dimensions = { Environment = "cloud-course", Probe = "public-api" }
  treat_missing_data = "notBreaching"
}
resource "aws_cloudwatch_metric_alarm" "api_gateway_errors" {
  count = var.access_mode == "api_gateway" ? 1 : 0
  alarm_name = "${local.name}-api-gateway-5xx"
  namespace = "AWS/ApiGateway"
  metric_name = "5xx"
  statistic = "Sum"
  comparison_operator = "GreaterThanThreshold"
  threshold = 5
  period = 60
  evaluation_periods = 2
  dimensions = { ApiId = aws_apigatewayv2_api.edge[0].id }
  treat_missing_data = "notBreaching"
}
resource "aws_cloudwatch_composite_alarm" "api_gateway_errors_serving" {
  count        = var.access_mode == "api_gateway" ? 1 : 0
  alarm_name   = "${local.name}-api-gateway-5xx-serving"
  alarm_actions = [aws_sns_topic.operations.arn]
  alarm_rule   = "ALARM(${jsonencode(aws_cloudwatch_metric_alarm.api_gateway_errors[0].alarm_name)}) AND ALARM(${jsonencode(aws_cloudwatch_metric_alarm.expected_up[0].alarm_name)})"
}
moved {
  from = aws_cloudwatch_metric_alarm.elb_errors
  to   = aws_cloudwatch_metric_alarm.elb_errors[0]
}
