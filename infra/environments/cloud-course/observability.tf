data "archive_file" "observability_probe" {
  count       = local.observability_probe_enabled ? 1 : 0
  type        = "zip"
  source_file = "${path.root}/../../aws/observability/probe.py"
  output_path = "${path.root}/.terraform/observability-probe.zip"
}

locals {
  observability_probe_enabled = contains(["public", "cloudfront", "api_gateway"], var.access_mode)
  observability_probe_names = ["availability", "heartbeat", "overdue", "config-error"]
  observability_alarm_names = concat(
    local.observability_probe_enabled ? [for name in local.observability_probe_names : "${local.name}-probe-${name}"] : [],
    local.public_edge_enabled ? concat(
      [for key in keys(local.target_metric_alarms) : "${local.name}-${key}-serving"],
      ["${local.name}-elb-5xx-serving", "${local.name}-expected-up"]
    ) : [],
    var.access_mode == "api_gateway" ? ["${local.name}-api-gateway-5xx-serving"] : []
  )
  api_gateway_widgets = [for api in aws_apigatewayv2_api.edge : {
    type = "metric", x = 0, y = 0, width = 24, height = 6
    properties = {
      title = "API Gateway — requests, 5xx and latency"
      region = local.region
      period = 60
      metrics = [
        ["AWS/ApiGateway", "Count", "ApiId", api.id, { id = "requests", stat = "Sum" }],
        ["AWS/ApiGateway", "5xx", "ApiId", api.id, { id = "errors", stat = "Sum" }],
        ["AWS/ApiGateway", "Latency", "ApiId", api.id, { stat = "p95", label = "Latency p95 (ms)", yAxis = "right" }],
        [{ expression = "IF(requests>0,100*errors/requests,0)", label = "5xx rate (%)", id = "rate", yAxis = "right" }]
      ]
    }
  }]
  alb_widgets = flatten([for alb in aws_lb.edge : [
    {
      type = "metric", x = 0, y = 6, width = 12, height = 6
      properties = {
        title = "ALB-generated and target 5xx", region = local.region, period = 60, stat = "Sum"
        metrics = [
          ["AWS/ApplicationELB", "HTTPCode_ELB_5XX_Count", "LoadBalancer", alb.arn_suffix],
          ["AWS/ApplicationELB", "HTTPCode_Target_5XX_Count", "LoadBalancer", alb.arn_suffix]
        ]
      }
    },
    {
      type = "metric", x = 12, y = 6, width = 12, height = 6
      properties = {
        title = "ALB target health and latency", region = local.region, period = 60
        metrics = concat(
          [for key, target in local.targets : ["AWS/ApplicationELB", "HealthyHostCount", "LoadBalancer", alb.arn_suffix, "TargetGroup", target, { label = "${key} healthy", stat = "Minimum" }]],
          [for key, target in local.targets : ["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", alb.arn_suffix, "TargetGroup", target, { label = "${key} latency p95 (s)", stat = "p95", yAxis = "right" }]]
        )
      }
    }
  ]])
  service_dashboard_namespaces = {
    utilization = { namespace = "AWS/ECS", names = ["CPUUtilization", "MemoryUtilization"] }
    counts = { namespace = "ECS/ContainerInsights", names = ["DesiredTaskCount", "RunningTaskCount", "PendingTaskCount"] }
  }
  service_dashboard_widgets = [for key, view in local.service_dashboard_namespaces : {
    type = "metric", x = key == "counts" ? 0 : 12, y = 12, width = 12, height = 6
    properties = {
      title = key == "counts" ? "ECS desired / running / pending" : "ECS CPU / memory"
      region = local.region, period = 60
      metrics = [for pair in setproduct(keys(aws_ecs_service.application), view.names) :
        [view.namespace, pair[1], "ClusterName", aws_ecs_cluster.main.name, "ServiceName", aws_ecs_service.application[pair[0]].name]
      ]
    }
  } if var.enable_applications]
  audit_log_sources = join(" | ", [for key in keys(local.application_services) : "SOURCE '${aws_cloudwatch_log_group.service[key].name}'"])
  probe_dashboard_widgets = [for active in (local.observability_probe_enabled ? [true] : []) : {
    type = "metric", x = 0, y = 24, width = 24, height = 6
    properties = {
      title = "Public API probe and monitoring health", region = local.region, period = 60
      metrics = [for metric in ["ExpectedUp", "Availability", "Heartbeat", "Overdue", "ConfigError"] : ["Ecommerce/Operations", metric, "Environment", "cloud-course", "Probe", "public-api"]]
    }
  }]
  observability_dashboard_widgets = concat(local.api_gateway_widgets, local.alb_widgets, local.service_dashboard_widgets, local.probe_dashboard_widgets, [
    { type = "metric", x = 0, y = 18, width = 12, height = 6, properties = { title = "Kafka host resources", region = local.region, view = "timeSeries", metrics = [["AWS/EC2", "CPUUtilization", "InstanceId", aws_instance.host["d"].id], ["CWAgent", "mem_used_percent", "InstanceId", aws_instance.host["d"].id], ["AWS/EC2", "CPUCreditBalance", "InstanceId", aws_instance.host["d"].id], ["CWAgent", "disk_used_percent", "InstanceId", aws_instance.host["d"].id, "path", "/srv/ecommerce/kafka", "fstype", "ext4"]] } },
    { type = "metric", x = 12, y = 18, width = 12, height = 6, properties = { title = "RDS", region = local.region, view = "timeSeries", metrics = [["AWS/RDS", "DatabaseConnections", "DBInstanceIdentifier", aws_db_instance.main.identifier], [".", "FreeableMemory", ".", "."], [".", "FreeStorageSpace", ".", "."]] } },
    { type = "log", x = 0, y = 30, width = 12, height = 6, properties = { title = "Request audit / correlate by requestId", region = local.region, view = "table", query = "${local.audit_log_sources} | filter ispresent(requestId) | fields @timestamp, service, requestId, trace_id, method, path, status, durationMs | sort @timestamp desc | limit 50" } },
    { type = "log", x = 12, y = 30, width = 12, height = 6, properties = { title = "Application errors", region = local.region, view = "table", query = "${local.audit_log_sources} | filter level = 'ERROR' or status >= 500 | fields @timestamp, service, requestId, trace_id, path, status, message | sort @timestamp desc | limit 50" } },
    { type = "text", x = 0, y = 36, width = 24, height = 2, properties = { markdown = "[Application Signals and X-Ray traces](https://${local.region}.console.aws.amazon.com/cloudwatch/home?region=${local.region}#application-signals/services) · service environment: `cloud-course`" } }
  ])
}

resource "aws_cloudwatch_log_group" "observability_probe" {
  count             = local.observability_probe_enabled ? 1 : 0
  name              = "/aws/lambda/${local.name}-observability-probe"
  retention_in_days = 7
}

resource "aws_ssm_parameter" "observability_expectation" {
  count       = local.observability_probe_enabled ? 1 : 0
  name        = "/ecommerce/cloud-course/operations/observability-expectation"
  type        = "String"
  description = "Operator-owned API availability expectation state"
  value = jsonencode({
    version = 1, state = "maintenance", owner = "00000000-0000-0000-0000-000000000000",
    release = var.image_release, account = var.aws_account_id, region = local.region,
    api_origin = local.api_origin, active_from = null, ends_at = null
  })
  lifecycle { ignore_changes = [value] }
}

resource "aws_iam_role" "observability_probe" {
  count = local.observability_probe_enabled ? 1 : 0
  name  = "${local.name}-observability-probe"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Principal = { Service = "lambda.amazonaws.com" }, Action = "sts:AssumeRole" }] })
}
resource "aws_iam_role_policy" "observability_probe" {
  count = local.observability_probe_enabled ? 1 : 0
  name  = "${local.name}-observability-probe"
  role  = aws_iam_role.observability_probe[0].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = ["ssm:GetParameter"], Resource = aws_ssm_parameter.observability_expectation[0].arn },
    { Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "${aws_cloudwatch_log_group.observability_probe[0].arn}:*" },
    { Effect = "Allow", Action = ["cloudwatch:PutMetricData"], Resource = "*", Condition = { StringEquals = { "cloudwatch:namespace" = "Ecommerce/Operations" } } }
  ] })
}
resource "aws_lambda_function" "observability_probe" {
  count            = local.observability_probe_enabled ? 1 : 0
  function_name    = "${local.name}-observability-probe"
  role             = aws_iam_role.observability_probe[0].arn
  handler          = "probe.handler"
  runtime          = "python3.12"
  filename         = data.archive_file.observability_probe[0].output_path
  source_code_hash = data.archive_file.observability_probe[0].output_base64sha256
  timeout          = 10
  memory_size      = 128
  reserved_concurrent_executions = 1
  environment { variables = { EXPECTATION_PARAMETER_NAME = aws_ssm_parameter.observability_expectation[0].name, API_ORIGIN = local.api_origin, AWS_ACCOUNT_ID = var.aws_account_id, APP_RELEASE = var.image_release } }
  depends_on = [aws_cloudwatch_log_group.observability_probe]
}
resource "aws_cloudwatch_event_rule" "observability_probe" {
  count               = local.observability_probe_enabled ? 1 : 0
  name                = "${local.name}-observability-probe"
  schedule_expression = "rate(1 minute)"
}
resource "aws_cloudwatch_event_target" "observability_probe" {
  count = local.observability_probe_enabled ? 1 : 0
  rule  = aws_cloudwatch_event_rule.observability_probe[0].name
  arn   = aws_lambda_function.observability_probe[0].arn
}
resource "aws_lambda_permission" "observability_probe" {
  count         = local.observability_probe_enabled ? 1 : 0
  statement_id  = "AllowEventBridgeInvoke"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.observability_probe[0].function_name
  principal     = "events.amazonaws.com"
  source_arn    = aws_cloudwatch_event_rule.observability_probe[0].arn
}
resource "aws_cloudwatch_metric_alarm" "observability_probe" {
  for_each            = local.observability_probe_enabled ? { for name in local.observability_probe_names : name => name } : {}
  alarm_name          = "${local.name}-probe-${each.key}"
  namespace           = "Ecommerce/Operations"
  metric_name         = each.key == "config-error" ? "ConfigError" : each.key == "availability" ? "Availability" : each.key == "heartbeat" ? "Heartbeat" : "Overdue"
  statistic           = each.key == "availability" ? "Minimum" : "Maximum"
  comparison_operator = each.key == "availability" || each.key == "heartbeat" ? "LessThanThreshold" : "GreaterThanThreshold"
  threshold           = each.key == "availability" || each.key == "heartbeat" ? 1 : 0
  period              = 60
  evaluation_periods  = each.key == "heartbeat" ? 3 : 2
  dimensions          = { Environment = "cloud-course", Probe = "public-api" }
  treat_missing_data  = each.key == "heartbeat" ? "breaching" : "notBreaching"
  alarm_actions       = [aws_sns_topic.operations.arn]
  depends_on          = [aws_sns_topic_policy.publish]
}
resource "aws_cloudwatch_dashboard" "operations" {
  dashboard_name = "${local.name}-operations"
  dashboard_body = jsonencode({ widgets = local.observability_dashboard_widgets })
}
