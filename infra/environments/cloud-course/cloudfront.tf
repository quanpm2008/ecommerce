variable "serve_frontend" {
  type        = bool
  default     = true
  description = "Set false to provision the private bucket before first upload or roll back to the API-only distribution."
}

locals {
  backend_methods    = ["DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT"]
  caching_disabled   = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"
  viewer_except_host = "b689b0a8-53d0-40ab-baf2-68738e2966ac"
}

data "aws_ec2_managed_prefix_list" "cloudfront_origin_facing" {
  count = var.access_mode == "cloudfront" ? 1 : 0
  name  = "com.amazonaws.global.cloudfront.origin-facing"
}

resource "aws_cloudfront_vpc_origin" "edge" {
  count = var.access_mode == "cloudfront" ? 1 : 0
  vpc_origin_endpoint_config {
    name                   = "${local.name}-origin"
    arn                    = aws_lb.edge[0].arn
    http_port              = 80
    https_port             = 443
    origin_protocol_policy = "http-only"
    origin_ssl_protocols {
      items    = ["TLSv1.2"]
      quantity = 1
    }
  }
  depends_on = [aws_internet_gateway.main, aws_vpc_security_group_ingress_rule.cloudfront_edge, aws_lb_listener.http, aws_lb_listener_rule.cloudfront_maintenance, aws_lb_listener_rule.cloudfront_api, aws_lb_listener_rule.cloudfront_pay_get, aws_lb_listener_rule.cloudfront_pay_post]
}

resource "aws_cloudfront_distribution" "edge" {
  count           = var.access_mode == "cloudfront" ? 1 : 0
  enabled         = true
  comment         = "${local.name} API and payment edge"
  is_ipv6_enabled = true
  price_class     = "PriceClass_100"

  origin {
    domain_name = aws_lb.edge[0].dns_name
    origin_id   = "private-alb"
    vpc_origin_config {
      vpc_origin_id = aws_cloudfront_vpc_origin.edge[0].id
    }
  }

  dynamic "origin" {
    for_each = var.serve_frontend ? [true] : []
    content {
      domain_name              = aws_s3_bucket.frontend[0].bucket_regional_domain_name
      origin_id                = "frontend"
      origin_access_control_id = aws_cloudfront_origin_access_control.frontend[0].id
    }
  }

  dynamic "ordered_cache_behavior" {
    for_each = var.serve_frontend ? ["/api/*", "/pay/*"] : []
    content {
      path_pattern             = ordered_cache_behavior.value
      target_origin_id         = "private-alb"
      viewer_protocol_policy   = "redirect-to-https"
      allowed_methods          = local.backend_methods
      cached_methods           = ["GET", "HEAD", "OPTIONS"]
      cache_policy_id          = local.caching_disabled
      origin_request_policy_id = local.viewer_except_host
      compress                 = false
    }
  }

  dynamic "ordered_cache_behavior" {
    for_each = var.serve_frontend ? [true] : []
    content {
      path_pattern           = "/assets/*"
      target_origin_id       = "frontend"
      viewer_protocol_policy = "redirect-to-https"
      allowed_methods        = ["GET", "HEAD"]
      cached_methods         = ["GET", "HEAD"]
      cache_policy_id        = "658327ea-f89d-4fab-a63d-7e88639e58f6"
      compress               = true
    }
  }

  default_cache_behavior {
    target_origin_id         = var.serve_frontend ? "frontend" : "private-alb"
    viewer_protocol_policy   = "redirect-to-https"
    allowed_methods          = var.serve_frontend ? ["GET", "HEAD"] : local.backend_methods
    cached_methods           = var.serve_frontend ? ["GET", "HEAD"] : ["GET", "HEAD", "OPTIONS"]
    cache_policy_id          = local.caching_disabled
    origin_request_policy_id = var.serve_frontend ? null : local.viewer_except_host
    compress                 = var.serve_frontend

    dynamic "function_association" {
      for_each = var.serve_frontend ? [true] : []
      content {
        event_type   = "viewer-request"
        function_arn = aws_cloudfront_function.frontend[0].arn
      }
    }
  }
  dynamic "custom_error_response" {
    for_each = toset([400, 403, 404, 405, 414, 500, 501, 502, 503, 504])
    content {
      error_code            = custom_error_response.value
      error_caching_min_ttl = 0
    }
  }

  restrictions {
    geo_restriction { restriction_type = "none" }
  }
  viewer_certificate { cloudfront_default_certificate = true }
  depends_on = [aws_lb_listener_rule.cloudfront_maintenance, aws_lb_listener_rule.cloudfront_api, aws_lb_listener_rule.cloudfront_pay_get, aws_lb_listener_rule.cloudfront_pay_post]
}
