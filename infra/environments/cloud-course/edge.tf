resource "aws_route53_zone" "main" { name = var.domain_name }
resource "aws_acm_certificate" "edge" {
  domain_name               = "api.${var.domain_name}"
  subject_alternative_names = ["pay.${var.domain_name}"]
  validation_method         = "DNS"
  lifecycle { create_before_destroy = true }
}
resource "aws_route53_record" "validation" {
  for_each = toset(["api", "pay"])
  zone_id  = aws_route53_zone.main.zone_id
  name     = one([for option in aws_acm_certificate.edge.domain_validation_options : option.resource_record_name if option.domain_name == "${each.value}.${var.domain_name}"])
  type     = "CNAME"
  records  = [one([for option in aws_acm_certificate.edge.domain_validation_options : option.resource_record_value if option.domain_name == "${each.value}.${var.domain_name}"])]
  ttl      = 60
}
resource "aws_acm_certificate_validation" "edge" {
  certificate_arn         = aws_acm_certificate.edge.arn
  validation_record_fqdns = [for record in aws_route53_record.validation : record.fqdn]
}
resource "aws_lb" "edge" {
  name                       = local.name
  load_balancer_type         = "application"
  internal                   = false
  ip_address_type            = "ipv4"
  subnets                    = [for subnet in aws_subnet.public : subnet.id]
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
  for_each = toset(["api", "pay"])
  zone_id  = aws_route53_zone.main.zone_id
  name     = "${each.value}.${var.domain_name}"
  type     = "A"
  alias {
    name                   = aws_lb.edge.dns_name
    zone_id                = aws_lb.edge.zone_id
    evaluate_target_health = true
  }
}
resource "aws_lb_target_group" "gateway" {
  name                              = "${local.name}-api"
  target_type                       = "instance"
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
}
resource "aws_lb_target_group" "simulator" {
  name                              = "${local.name}-pay"
  target_type                       = "instance"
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
}
resource "aws_lb_target_group_attachment" "gateway" {
  target_group_arn = aws_lb_target_group.gateway.arn
  target_id        = aws_instance.host["a"].id
  port             = 8081
}
resource "aws_lb_target_group_attachment" "simulator" {
  target_group_arn = aws_lb_target_group.simulator.arn
  target_id        = aws_instance.host["c"].id
  port             = 8089
}
resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.edge.arn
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
  listener_arn = aws_lb_listener.http.arn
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
  load_balancer_arn = aws_lb.edge.arn
  port              = 443
  protocol          = "HTTPS"
  certificate_arn   = aws_acm_certificate_validation.edge.certificate_arn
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
  listener_arn = aws_lb_listener.https.arn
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
  listener_arn = aws_lb_listener.https.arn
  priority     = 100
  depends_on   = [aws_lb_listener_rule.maintenance]
  condition {
    host_header { values = ["api.${var.domain_name}"] }
  }
  condition {
    path_pattern { values = ["/api/v1/*"] }
  }
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway.arn
  }
}
resource "aws_lb_listener_rule" "pay_get" {
  listener_arn = aws_lb_listener.https.arn
  priority     = 110
  depends_on   = [aws_lb_listener_rule.maintenance]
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
    target_group_arn = aws_lb_target_group.simulator.arn
  }
}
resource "aws_lb_listener_rule" "pay_post" {
  listener_arn = aws_lb_listener.https.arn
  priority     = 120
  depends_on   = [aws_lb_listener_rule.maintenance]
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
    target_group_arn = aws_lb_target_group.simulator.arn
  }
}
