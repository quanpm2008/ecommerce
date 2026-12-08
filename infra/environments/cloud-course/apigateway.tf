resource "aws_security_group" "api_gateway_vpc_link" {
  count       = var.access_mode == "api_gateway" ? 1 : 0
  name        = "${local.name}-api-vpc-link"
  description = "API Gateway VPC Link to internal ALB"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_egress_rule" "api_gateway_alb" {
  count                        = var.access_mode == "api_gateway" ? 1 : 0
  security_group_id            = aws_security_group.api_gateway_vpc_link[0].id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
}

resource "aws_apigatewayv2_api" "edge" {
  count         = var.access_mode == "api_gateway" ? 1 : 0
  name          = "${local.name}-edge"
  protocol_type = "HTTP"
}

resource "aws_apigatewayv2_vpc_link" "edge" {
  count              = var.access_mode == "api_gateway" ? 1 : 0
  name               = "${local.name}-edge"
  security_group_ids = [aws_security_group.api_gateway_vpc_link[0].id]
  subnet_ids         = [for subnet in aws_subnet.database : subnet.id]
}

resource "aws_apigatewayv2_integration" "edge" {
  count                  = var.access_mode == "api_gateway" ? 1 : 0
  api_id                 = aws_apigatewayv2_api.edge[0].id
  integration_type       = "HTTP_PROXY"
  integration_method     = "ANY"
  integration_uri        = aws_lb_listener.http[0].arn
  connection_type        = "VPC_LINK"
  connection_id          = aws_apigatewayv2_vpc_link.edge[0].id
  payload_format_version = "1.0"
  timeout_milliseconds   = 30000
  request_parameters = {
    "overwrite:path"                   = "$request.path"
    "overwrite:header.X-Ecommerce-Client-Ip" = "$context.identity.sourceIp"
  }
}

locals {
  api_gateway_routes = {
    "ANY /api/v1/{proxy+}"       = "gateway"
    "GET /pay/{token}"           = "simulator"
    "POST /pay/{token}/confirm"  = "simulator"
  }
}

resource "aws_apigatewayv2_route" "edge" {
  for_each  = var.access_mode == "api_gateway" ? local.api_gateway_routes : {}
  api_id    = aws_apigatewayv2_api.edge[0].id
  route_key = each.key
  target    = "integrations/${aws_apigatewayv2_integration.edge[0].id}"
}

resource "aws_apigatewayv2_stage" "edge" {
  count       = var.access_mode == "api_gateway" ? 1 : 0
  api_id      = aws_apigatewayv2_api.edge[0].id
  name        = "$default"
  auto_deploy = true
  depends_on  = [aws_apigatewayv2_route.edge]
}
