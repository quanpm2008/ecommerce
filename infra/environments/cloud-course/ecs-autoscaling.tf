locals {
  autoscaling_services = {
    gateway-service = {
      min_capacity       = 1
      max_capacity       = 3
      cpu_target         = 65
      memory_target      = null
      alb_rps_target     = 800
      scale_out_cooldown = 60
      scale_in_cooldown  = 300
    }
    product-service = {
      min_capacity       = 1
      max_capacity       = 3
      cpu_target         = 65
      memory_target      = 75
      alb_rps_target     = null
      scale_out_cooldown = 120
      scale_in_cooldown  = 300
    }
    order-service = {
      min_capacity       = 1
      max_capacity       = 2
      cpu_target         = 65
      memory_target      = 75
      alb_rps_target     = null
      scale_out_cooldown = 180
      scale_in_cooldown  = 300
    }
    identity-service = {
      min_capacity       = 1
      max_capacity       = 2
      cpu_target         = 65
      memory_target      = 75
      alb_rps_target     = null
      scale_out_cooldown = 180
      scale_in_cooldown  = 300
    }
    cart-service = {
      min_capacity       = 1
      max_capacity       = 2
      cpu_target         = 65
      memory_target      = null
      alb_rps_target     = null
      scale_out_cooldown = 90
      scale_in_cooldown  = 300
    }
  }
}

resource "aws_appautoscaling_target" "ecs" {
  for_each           = local.enable_ecs ? local.autoscaling_services : {}
  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.main.name}/${aws_ecs_service.application[each.key].name}"
  min_capacity       = each.value.min_capacity
  max_capacity       = each.value.max_capacity

  lifecycle {
    ignore_changes = [suspended_state]
  }
}

resource "aws_appautoscaling_policy" "ecs_cpu" {
  for_each           = local.enable_ecs ? local.autoscaling_services : {}
  name               = "${local.name}-${each.key}-cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.ecs[each.key].service_namespace
  scalable_dimension = aws_appautoscaling_target.ecs[each.key].scalable_dimension
  resource_id        = aws_appautoscaling_target.ecs[each.key].resource_id

  target_tracking_scaling_policy_configuration {
    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
    target_value       = each.value.cpu_target
    scale_out_cooldown = each.value.scale_out_cooldown
    scale_in_cooldown  = each.value.scale_in_cooldown
  }
}

resource "aws_appautoscaling_policy" "ecs_memory" {
  for_each           = local.enable_ecs ? { for k, v in local.autoscaling_services : k => v if v.memory_target != null } : {}
  name               = "${local.name}-${each.key}-memory"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.ecs[each.key].service_namespace
  scalable_dimension = aws_appautoscaling_target.ecs[each.key].scalable_dimension
  resource_id        = aws_appautoscaling_target.ecs[each.key].resource_id

  target_tracking_scaling_policy_configuration {
    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageMemoryUtilization"
    }
    target_value       = each.value.memory_target
    scale_out_cooldown = each.value.scale_out_cooldown
    scale_in_cooldown  = each.value.scale_in_cooldown
  }
}

resource "aws_appautoscaling_policy" "gateway_alb_requests" {
  count              = local.enable_ecs && contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  name               = "${local.name}-gateway-alb-requests"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.ecs["gateway-service"].service_namespace
  scalable_dimension = aws_appautoscaling_target.ecs["gateway-service"].scalable_dimension
  resource_id        = aws_appautoscaling_target.ecs["gateway-service"].resource_id

  target_tracking_scaling_policy_configuration {
    predefined_metric_specification {
      predefined_metric_type = "ALBRequestCountPerTarget"
      resource_label         = "${aws_lb.edge[0].arn_suffix}/${aws_lb_target_group.gateway[0].arn_suffix}"
    }
    target_value       = local.autoscaling_services["gateway-service"].alb_rps_target
    scale_out_cooldown = local.autoscaling_services["gateway-service"].scale_out_cooldown
    scale_in_cooldown  = local.autoscaling_services["gateway-service"].scale_in_cooldown
  }
}
