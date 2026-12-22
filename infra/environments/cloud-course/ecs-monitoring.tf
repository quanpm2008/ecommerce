locals {
  ecs_alarm_specs = {
    for pair in setproduct(keys(local.application_services), ["CPUUtilization", "MemoryUtilization"]) : "${pair[0]}-${lower(pair[1])}" => {
      service = pair[0]
      metric  = pair[1]
      threshold = pair[1] == "CPUUtilization" ? 80 : 85
    }
  }
}
resource "aws_cloudwatch_metric_alarm" "ecs_service" {
  for_each            = var.enable_applications ? local.ecs_alarm_specs : {}
  alarm_name          = "${local.name}-ecs-${each.key}"
  namespace           = "AWS/ECS"
  metric_name         = each.value.metric
  statistic           = "Average"
  comparison_operator = "GreaterThanThreshold"
  threshold           = each.value.threshold
  period              = 60
  evaluation_periods  = 2
  dimensions = {
    ClusterName = aws_ecs_cluster.main.name
    ServiceName = aws_ecs_service.application[each.value.service].name
  }
  treat_missing_data = "notBreaching"
  alarm_actions      = [aws_sns_topic.operations.arn]
}
