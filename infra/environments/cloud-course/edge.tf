resource "aws_route53_zone" "main" {
  count = var.access_mode == "public" ? 1 : 0
  name  = var.domain_name
}
resource "aws_acm_certificate" "edge" {
  count = var.access_mode == "public" ? 1 : 0
  domain_name               = "api.${var.domain_name}"
  subject_alternative_names = ["pay.${var.domain_name}"]
  validation_method         = "DNS"
  lifecycle { create_before_destroy = true }
}
resource "aws_route53_record" "validation" {
  for_each = var.access_mode == "public" ? toset(["api", "pay"]) : toset([])
  zone_id  = aws_route53_zone.main[0].zone_id
  name     = one([for option in aws_acm_certificate.edge[0].domain_validation_options : option.resource_record_name if option.domain_name == "${each.value}.${var.domain_name}"])
  type     = "CNAME"
  records  = [one([for option in aws_acm_certificate.edge[0].domain_validation_options : option.resource_record_value if option.domain_name == "${each.value}.${var.domain_name}"])]
  ttl      = 60
}
resource "aws_acm_certificate_validation" "edge" {
  count = var.access_mode == "public" ? 1 : 0
  certificate_arn         = aws_acm_certificate.edge[0].arn
  validation_record_fqdns = [for record in aws_route53_record.validation : record.fqdn]
}
resource "aws_lb" "edge" {
  count = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  name                       = local.name
  load_balancer_type         = "application"
  internal                   = var.access_mode != "public"
  ip_address_type            = "ipv4"
  subnets                    = var.access_mode == "public" ? [for subnet in aws_subnet.public : subnet.id] : [for subnet in aws_subnet.database : subnet.id]
  security_groups            = [aws_security_group.alb.id]
  preserve_host_header       = true
  xff_header_processing_mode = "append"
  enable_xff_client_port     = false
  enable_deletion_protection = true
  access_logs {
    enabled = false
    bucket  = ""
  }
  drop_invalid_header_fields = true
}
resource "aws_route53_record" "public" {
  for_each = var.access_mode == "public" ? toset(["api", "pay"]) : toset([])
  zone_id  = aws_route53_zone.main[0].zone_id
  name     = "${each.value}.${var.domain_name}"
  type     = "A"
  alias {
    name                   = aws_lb.edge[0].dns_name
    zone_id                = aws_lb.edge[0].zone_id
    evaluate_target_health = true
  }
}
resource "aws_lb_target_group" "gateway" {
  count = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  name                              = "${local.name}-api-ecs"
  target_type                       = "ip"
  port                              = 8081
  protocol                          = "HTTP"
  vpc_id                            = aws_vpc.main.id
  load_balancing_cross_zone_enabled = "true"
  deregistration_delay              = 60
  health_check {
    path     = "/actuator/health"
    port     = "traffic-port"
    protocol = "HTTP"
    matcher  = "200"
  }
  lifecycle { create_before_destroy = true }
}
resource "aws_lb_target_group" "simulator" {
  count = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  name                              = "${local.name}-pay-ecs"
  target_type                       = "ip"
  port                              = 8089
  protocol                          = "HTTP"
  vpc_id                            = aws_vpc.main.id
  load_balancing_cross_zone_enabled = "true"
  deregistration_delay              = 60
  health_check {
    path     = "/__sim/health"
    port     = "traffic-port"
    protocol = "HTTP"
    matcher  = "200"
  }
  lifecycle { create_before_destroy = true }
}
resource "aws_lb_listener" "http" {
  count = contains(["public", "cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  load_balancer_arn = aws_lb.edge[0].arn
  port              = 80
  protocol          = "HTTP"
  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}
resource "aws_lb_listener_rule" "https_redirect" {
  count = var.access_mode == "public" ? 1 : 0
  listener_arn = aws_lb_listener.http[0].arn
  priority     = 100
  condition {
    host_header { values = ["api.${var.domain_name}", "pay.${var.domain_name}"] }
  }
  action {
    type = "redirect"
    redirect {
      port        = "443"
      protocol    = "HTTPS"
      status_code = "HTTP_301"
    }
  }
}
resource "aws_lb_listener" "https" {
  count = var.access_mode == "public" ? 1 : 0
  load_balancer_arn = aws_lb.edge[0].arn
  port              = 443
  protocol          = "HTTPS"
  certificate_arn   = aws_acm_certificate_validation.edge[0].certificate_arn
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}
resource "aws_lb_listener_rule" "maintenance" {
  count = var.access_mode == "public" ? 1 : 0
  listener_arn = aws_lb_listener.https[0].arn
  priority     = 1
  condition {
    host_header { values = ["api.${var.domain_name}", "pay.${var.domain_name}"] }
  }
  action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "503"
      message_body = "Service temporarily unavailable"
    }
  }
}
resource "aws_lb_listener_rule" "api" {
  count = var.access_mode == "public" ? 1 : 0
  listener_arn = aws_lb_listener.https[0].arn
  priority     = 100
  depends_on   = [aws_lb_listener_rule.maintenance[0]]
  condition {
    host_header { values = ["api.${var.domain_name}"] }
  }
  condition {
    path_pattern { values = ["/api/v1/*"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway[0].arn
  }
}
resource "aws_lb_listener_rule" "pay_get" {
  count = var.access_mode == "public" ? 1 : 0
  listener_arn = aws_lb_listener.https[0].arn
  priority     = 110
  depends_on   = [aws_lb_listener_rule.maintenance[0]]
  condition {
    host_header { values = ["pay.${var.domain_name}"] }
  }
  condition {
    http_request_method { values = ["GET"] }
  }
  condition {
    path_pattern { regex_values = ["^/pay/[^/]+$"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.simulator[0].arn
  }
}
resource "aws_lb_listener_rule" "pay_post" {
  count = var.access_mode == "public" ? 1 : 0
  listener_arn = aws_lb_listener.https[0].arn
  priority     = 120
  depends_on   = [aws_lb_listener_rule.maintenance[0]]
  condition {
    host_header { values = ["pay.${var.domain_name}"] }
  }
  condition {
    http_request_method { values = ["POST"] }
  }
  condition {
    path_pattern { regex_values = ["^/pay/[^/]+/confirm$"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.simulator[0].arn
  }
}
resource "aws_lb_listener_rule" "cloudfront_maintenance" {
  count        = contains(["cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  listener_arn = aws_lb_listener.http[0].arn
  priority     = 1
  condition {
    path_pattern { values = ["/*"] }
  }
  action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "503"
      message_body = "Service temporarily unavailable"
    }
  }
}
resource "aws_lb_listener_rule" "cloudfront_api" {
  count        = contains(["cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  listener_arn = aws_lb_listener.http[0].arn
  priority     = 100
  depends_on   = [aws_lb_listener_rule.cloudfront_maintenance]
  condition {
    path_pattern { values = ["/api/v1/*"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway[0].arn
  }
}
resource "aws_lb_listener_rule" "cloudfront_pay_get" {
  count        = contains(["cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  listener_arn = aws_lb_listener.http[0].arn
  priority     = 110
  depends_on   = [aws_lb_listener_rule.cloudfront_maintenance]
  condition {
    http_request_method { values = ["GET"] }
  }
  condition {
    path_pattern { regex_values = ["^/pay/[^/]+$"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.simulator[0].arn
  }
}
resource "aws_lb_listener_rule" "cloudfront_pay_post" {
  count        = contains(["cloudfront", "api_gateway"], var.access_mode) ? 1 : 0
  listener_arn = aws_lb_listener.http[0].arn
  priority     = 120
  depends_on   = [aws_lb_listener_rule.cloudfront_maintenance]
  condition {
    http_request_method { values = ["POST"] }
  }
  condition {
    path_pattern { regex_values = ["^/pay/[^/]+/confirm$"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.simulator[0].arn
  }
}
moved {
  from = aws_route53_zone.main
  to   = aws_route53_zone.main[0]
}
moved {
  from = aws_acm_certificate.edge
  to   = aws_acm_certificate.edge[0]
}
moved {
  from = aws_acm_certificate_validation.edge
  to   = aws_acm_certificate_validation.edge[0]
}
moved {
  from = aws_lb.edge
  to   = aws_lb.edge[0]
}
moved {
  from = aws_lb_target_group.gateway
  to   = aws_lb_target_group.gateway[0]
}
moved {
  from = aws_lb_target_group.simulator
  to   = aws_lb_target_group.simulator[0]
}
moved {
  from = aws_lb_listener.http
  to   = aws_lb_listener.http[0]
}
moved {
  from = aws_lb_listener.https
  to   = aws_lb_listener.https[0]
}
moved {
  from = aws_lb_listener_rule.https_redirect
  to   = aws_lb_listener_rule.https_redirect[0]
}
moved {
  from = aws_lb_listener_rule.maintenance
  to   = aws_lb_listener_rule.maintenance[0]
}
moved {
  from = aws_lb_listener_rule.api
  to   = aws_lb_listener_rule.api[0]
}
moved {
  from = aws_lb_listener_rule.pay_get
  to   = aws_lb_listener_rule.pay_get[0]
}
moved {
  from = aws_lb_listener_rule.pay_post
  to   = aws_lb_listener_rule.pay_post[0]
}
