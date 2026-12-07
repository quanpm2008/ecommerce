locals {
  task_ingress = { for key, flow in merge(
    { alb_gateway = { source = "alb", target = "gateway-service", port = 8081 }, alb_payment_page = { source = "alb", target = "payment-service", port = 8089 } },
    (var.access_mode == "ssm" ? { remote_gateway = { source = "host_d", target = "gateway-service", port = 8081 }, remote_simulator = { source = "host_d", target = "payment-service", port = 8089 } } : {}),
    { for service in keys(local.application_services) : "${service}_discovery" => { source = service, target = "discovery-service", port = 8761 } if service != "discovery-service" },
    { for caller in keys(local.application_services) : "${caller}_gateway" => { source = "gateway-service", target = caller, port = local.application_services[caller].port } if caller != "gateway-service" && caller != "discovery-service" },
    { identity_order = { source = "identity-service", target = "order-service", port = 8085 }, identity_finance = { source = "identity-service", target = "finance-service", port = 8082 }, product_order = { source = "product-service", target = "order-service", port = 8085 }, product_notification = { source = "product-service", target = "notification-service", port = 8084 }, cart_product = { source = "cart-service", target = "product-service", port = 8087 }, cart_order = { source = "cart-service", target = "order-service", port = 8085 }, order_product = { source = "order-service", target = "product-service", port = 8087 }, order_cart = { source = "order-service", target = "cart-service", port = 8080 }, order_payment = { source = "order-service", target = "payment-service", port = 8086 }, order_finance = { source = "order-service", target = "finance-service", port = 8082 }, payment_order = { source = "payment-service", target = "order-service", port = 8085 }, finance_order = { source = "finance-service", target = "order-service", port = 8085 }, finance_payment = { source = "finance-service", target = "payment-service", port = 8086 } },
    { for service in ["product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service"] : "${service}_identity" => { source = service, target = "identity-service", port = 8083 } },
    { for service in ["identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service"] : "${service}_rds" => { source = service, target = "database", port = 5432 } },
    { for service in ["identity-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service"] : "${service}_kafka" => { source = service, target = "host_d", port = 9092 } }
  ) : key => flow if flow.source != "alb" || var.access_mode == "public" }
}
resource "aws_security_group" "task" {
  for_each    = local.application_services
  name        = "${local.name}-${each.key}-task"
  description = "Fargate task network boundary"
  vpc_id      = aws_vpc.main.id
}
resource "aws_security_group" "bootstrap" {
  name        = "${local.name}-bootstrap-task"
  description = "One-off database provisioning task"
  vpc_id      = aws_vpc.main.id
}
resource "aws_vpc_security_group_ingress_rule" "task" {
  for_each                     = local.task_ingress
  security_group_id            = each.value.target == "database" ? aws_security_group.database.id : each.value.target == "host_d" ? aws_security_group.host["d"].id : aws_security_group.task[each.value.target].id
  referenced_security_group_id = each.value.source == "alb" ? aws_security_group.alb.id : each.value.source == "host_d" ? aws_security_group.host["d"].id : aws_security_group.task[each.value.source].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}
resource "aws_vpc_security_group_egress_rule" "task" {
  for_each                     = local.task_ingress
  security_group_id            = each.value.source == "alb" ? aws_security_group.alb.id : each.value.source == "host_d" ? aws_security_group.host["d"].id : aws_security_group.task[each.value.source].id
  referenced_security_group_id = each.value.target == "database" ? aws_security_group.database.id : each.value.target == "host_d" ? aws_security_group.host["d"].id : aws_security_group.task[each.value.target].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}
resource "aws_vpc_security_group_egress_rule" "host_d_remote" {
  for_each                     = var.access_mode == "ssm" ? { gateway = 8081, simulator = 8089 } : {}
  security_group_id            = aws_security_group.host["d"].id
  referenced_security_group_id = each.key == "gateway" ? aws_security_group.task["gateway-service"].id : aws_security_group.task["payment-service"].id
  ip_protocol                  = "tcp"
  from_port                    = each.value
  to_port                      = each.value
}
resource "aws_vpc_security_group_ingress_rule" "bootstrap_database" {
  security_group_id            = aws_security_group.database.id
  referenced_security_group_id = aws_security_group.bootstrap.id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}
resource "aws_vpc_security_group_egress_rule" "bootstrap_database" {
  security_group_id            = aws_security_group.bootstrap.id
  referenced_security_group_id = aws_security_group.database.id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}
resource "aws_vpc_security_group_egress_rule" "task_https" {
  for_each          = local.application_services
  security_group_id = aws_security_group.task[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
resource "aws_vpc_security_group_egress_rule" "bootstrap_https" {
  security_group_id = aws_security_group.bootstrap.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
