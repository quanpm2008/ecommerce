locals {
  application_services = {
    discovery-service = { cpu = 256, memory = 512, container = "discovery-service", port = 8761, db = false }
    gateway-service = { cpu = 512, memory = 1024, container = "gateway-service", port = 8081, db = false }
    identity-service = { cpu = 512, memory = 2048, container = "identity-service", port = 8083, db = true }
    product-service = { cpu = 512, memory = 2048, container = "product-service", port = 8087, db = true }
    cart-service = { cpu = 256, memory = 1024, container = "cart-service", port = 8080, db = true }
    order-service = { cpu = 512, memory = 2048, container = "order-service", port = 8085, db = true }
    payment-service = { cpu = 512, memory = 2048, container = "payment-service", port = 8086, db = true }
    finance-service = { cpu = 512, memory = 2048, container = "finance-service", port = 8082, db = true }
    notification-service = { cpu = 256, memory = 1024, container = "notification-service", port = 8084, db = true }
  }
  runtime_secret_properties = {
    identity-service = ["spring.datasource.username", "spring.datasource.password", "identity.token.signing-key", "identity.obligations.service-token", "identity.internal.clients.cart-service", "identity.internal.clients.order-service", "identity.internal.clients.product-service", "identity.internal.clients.payment-service", "identity.internal.clients.finance-service", "identity.internal.clients.notification-service"]
    product-service = ["spring.datasource.username", "spring.datasource.password", "internal.security.service-token", "product.order.service-token", "product.notification.service-token", "product.internal.tokens.order", "product.internal.tokens.cart"]
    cart-service = ["spring.datasource.username", "spring.datasource.password", "cart.internal.service-token", "cart.internal.order-token", "cart.product-token", "cart.order-token"]
    order-service = ["spring.datasource.username", "spring.datasource.password", "order.identity.service-token", "order.product.service-token", "order.cart.service-token", "order.payment.service-token", "order.finance.service-token", "order.internal.tokens.product", "order.internal.tokens.cart", "order.internal.tokens.payment", "order.internal.tokens.finance", "order.internal.tokens.identity", "order.checkout.quote-key"]
    payment-service = ["spring.datasource.username", "spring.datasource.password", "payment.order.credential", "payment.identity.service-token", "payment.internal.order-token", "payment.internal.finance-token", "payment.provider.credential", "payment.provider.webhook-secret"]
    finance-service = ["spring.datasource.username", "spring.datasource.password", "finance.identity.service-token", "finance.order.credential", "finance.payment.credential", "finance.internal.tokens.order", "finance.internal.tokens.identity"]
    notification-service = ["spring.datasource.username", "spring.datasource.password", "notification.internal.service-token", "notification.internal.clients.identity-service", "notification.internal.clients.product-service", "notification.internal.clients.order-service", "notification.internal.clients.payment-service", "notification.internal.clients.finance-service"]
  }
  runtime_secret_environment = { for service, properties in local.runtime_secret_properties : service => { for key in properties : key => "CONFIG_SECRET_${upper(replace(replace(key, ".", "_"), "-", "_"))}" } }
  required_runtime_secrets_valid = alltrue([for service, properties in local.runtime_secret_properties : try(toset(keys(var.runtime_secret_arns[service])) == toset(properties), false)]) && try(toset(keys(var.runtime_secret_arns["payment-simulator"])) == toset(["SIMULATOR_DB_USERNAME", "SIMULATOR_DB_PASSWORD", "SIMULATOR_CREDENTIAL", "SIMULATOR_WEBHOOK_SECRET"]), false)
  provider_secret_arns_aligned = try(var.runtime_secret_arns["payment-service"]["payment.provider.credential"] == var.runtime_secret_arns["payment-simulator"]["SIMULATOR_CREDENTIAL"] && var.runtime_secret_arns["payment-service"]["payment.provider.webhook-secret"] == var.runtime_secret_arns["payment-simulator"]["SIMULATOR_WEBHOOK_SECRET"] && var.runtime_secret_arns["payment-service"]["spring.datasource.username"] != var.runtime_secret_arns["payment-simulator"]["SIMULATOR_DB_USERNAME"] && var.runtime_secret_arns["payment-service"]["spring.datasource.password"] != var.runtime_secret_arns["payment-simulator"]["SIMULATOR_DB_PASSWORD"], false)
  bootstrap_password_arns_aligned = try(var.bootstrap_runtime_secret_arns["identity_app"] == var.runtime_secret_arns["identity-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["product_app"] == var.runtime_secret_arns["product-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["cart_app"] == var.runtime_secret_arns["cart-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["order_app"] == var.runtime_secret_arns["order-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["payment_app"] == var.runtime_secret_arns["payment-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["finance_app"] == var.runtime_secret_arns["finance-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["notification_app"] == var.runtime_secret_arns["notification-service"]["spring.datasource.password"] && var.bootstrap_runtime_secret_arns["simulator_app"] == var.runtime_secret_arns["payment-simulator"]["SIMULATOR_DB_PASSWORD"], false)
  task_execution_secret_arns = { for service in keys(local.application_services) : service => (service == "payment-service" ? concat(try(values(var.runtime_secret_arns[service]), []), try(values(var.runtime_secret_arns["payment-simulator"]), [])) : try(values(var.runtime_secret_arns[service]), [])) }
  api_origin = var.access_mode == "ssm" ? "https://localhost:8443" : (var.access_mode == "cloudfront" ? "https://${aws_cloudfront_distribution.edge[0].domain_name}" : (var.access_mode == "api_gateway" ? aws_apigatewayv2_api.edge[0].api_endpoint : "https://api.${var.domain_name}"))
  pay_origin = var.access_mode == "ssm" ? "https://localhost:8444" : (var.access_mode == "cloudfront" ? "https://${aws_cloudfront_distribution.edge[0].domain_name}" : (var.access_mode == "api_gateway" ? aws_apigatewayv2_api.edge[0].api_endpoint : "https://pay.${var.domain_name}"))
  frontend_origin = var.access_mode == "ssm" ? (var.frontend_origin == null ? "https://localhost:8445" : var.frontend_origin) : (var.access_mode == "cloudfront" ? (var.frontend_origin == null ? "https://${aws_cloudfront_distribution.edge[0].domain_name}" : var.frontend_origin) : (var.access_mode == "api_gateway" ? aws_apigatewayv2_api.edge[0].api_endpoint : var.frontend_origin))
  runtime_environment = jsondecode(templatefile("${path.module}/../../aws/fargate-services.json.tftpl", {
    region = local.region
    rds_host = aws_db_instance.main.address
    media_bucket = aws_s3_bucket.media.id
    frontend_origin = local.frontend_origin
    api_origin = local.api_origin
    pay_origin = local.pay_origin
    alb_trusted_cidrs = join(",", contains(["cloudfront", "api_gateway"], var.access_mode) ? [for subnet in aws_subnet.database : subnet.cidr_block] : [for subnet in aws_subnet.public : subnet.cidr_block])
    gateway_alb_enabled = contains(["public", "cloudfront", "api_gateway"], var.access_mode)
    gateway_cloudfront_enabled = var.access_mode == "cloudfront"
    gateway_api_gateway_enabled = var.access_mode == "api_gateway"
    rds_ca_bundle_base64 = base64encode(var.rds_ca_bundle_pem)
  }))
  enable_ecs = var.enable_applications
}

resource "aws_service_discovery_private_dns_namespace" "application" {
  name        = "ecommerce.internal"
  description = "Private ECS task discovery"
  vpc         = aws_vpc.main.id
}
resource "aws_service_discovery_service" "application" {
  for_each = local.application_services
  name     = each.key
  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.application.id
    routing_policy = "MULTIVALUE"
    dns_records {
      ttl  = 10
      type = "A"
    }
  }
  health_check_custom_config { failure_threshold = 1 }
}
resource "aws_ecs_cluster" "main" {
  name = local.name
  setting {
    name  = "containerInsights"
    value = "enabled"
  }
}
resource "aws_ecr_repository" "bootstrap" {
  name                 = "ecommerce/cloud-course/deployment-bootstrap"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  image_scanning_configuration { scan_on_push = true }
  encryption_configuration { encryption_type = "AES256" }
}
resource "aws_iam_role" "task_execution" {
  for_each = local.enable_ecs ? local.application_services : {}
  name     = "${local.name}-${each.key}-execution"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Principal = { Service = "ecs-tasks.amazonaws.com" }, Action = "sts:AssumeRole", Condition = { StringEquals = { "aws:SourceAccount" = var.aws_account_id }, ArnLike = { "aws:SourceArn" = "arn:aws:ecs:${local.region}:${var.aws_account_id}:*" } } }] })
}
resource "aws_iam_role" "task" {
  for_each = local.enable_ecs ? local.application_services : {}
  name     = "${local.name}-${each.key}-task"
  assume_role_policy = aws_iam_role.task_execution[each.key].assume_role_policy
}
resource "aws_iam_role_policy" "task_execution" {
  for_each = local.enable_ecs ? local.application_services : {}
  name     = "ecs-execution"
  role     = aws_iam_role.task_execution[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [
        { Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*" },
        { Effect = "Allow", Action = ["ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer", "ecr:BatchGetImage"], Resource = each.key == "payment-service" ? [aws_ecr_repository.service["payment-service"].arn, aws_ecr_repository.service["payment-simulator"].arn] : [aws_ecr_repository.service[each.value.container].arn] },
        { Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = each.key == "payment-service" ? [for key in ["payment-service", "payment-simulator"] : "${aws_cloudwatch_log_group.service[key].arn}:*"] : ["${aws_cloudwatch_log_group.service[each.value.container].arn}:*"] },
        { Sid = "NeverAccessTerraformState", Effect = "Deny", Action = "s3:*", Resource = ["arn:aws:s3:::${local.state_bucket}", "arn:aws:s3:::${local.state_bucket}/*"] }
      ],
      length(local.task_execution_secret_arns[each.key]) == 0 ? [] : [
        { Effect = "Allow", Action = ["ssm:GetParameters"], Resource = local.task_execution_secret_arns[each.key] }
      ],
      var.runtime_kms_key_arn == null || length(local.task_execution_secret_arns[each.key]) == 0 ? [] : [
        { Effect = "Allow", Action = ["kms:Decrypt"], Resource = var.runtime_kms_key_arn, Condition = { StringEquals = { "kms:ViaService" = "ssm.${local.region}.amazonaws.com" }, "ForAnyValue:StringLike" = { "kms:EncryptionContext:PARAMETER_ARN" = local.task_execution_secret_arns[each.key] } } }
      ]
    )
  })
}
resource "aws_iam_role_policy" "task_permissions" {
  for_each = local.enable_ecs ? local.application_services : {}
  name     = "ecs-runtime"
  role     = aws_iam_role.task[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [{ Sid = "NeverAccessTerraformState", Effect = "Deny", Action = "s3:*", Resource = ["arn:aws:s3:::${local.state_bucket}", "arn:aws:s3:::${local.state_bucket}/*"] }],
      flatten([
        for service, permissions in {
          identity-service = [
            { Effect = "Allow", Action = ["s3:ListBucket"], Resource = [aws_s3_bucket.media.arn] },
            { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = ["${aws_s3_bucket.media.arn}/avatars/*"] }
          ]
          product-service = [
            { Effect = "Allow", Action = ["s3:ListBucket"], Resource = [aws_s3_bucket.media.arn] },
            { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = ["${aws_s3_bucket.media.arn}/tmp/product_media/*", "${aws_s3_bucket.media.arn}/tmp/review_media/*"] }
          ]
        } : permissions if each.key == service
      ])
    )
  })
}
resource "aws_ecs_task_definition" "application" {
  for_each                 = local.enable_ecs ? local.application_services : {}
  family                   = "${local.name}-${each.key}"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = each.value.cpu
  memory                   = each.value.memory
  task_role_arn            = aws_iam_role.task[each.key].arn
  execution_role_arn       = aws_iam_role.task_execution[each.key].arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }
  container_definitions = jsonencode([for container_name in (each.key == "payment-service" ? ["payment-service", "payment-simulator"] : [each.key]) : {
    name      = container_name
    image     = "${aws_ecr_repository.service[container_name].repository_url}@${var.image_digests[container_name]}"
    essential = true
    user      = "10001"
    memory    = container_name == "payment-simulator" ? 512 : (container_name == "payment-service" || container_name == "finance-service" ? 1536 : local.application_services[each.key].memory)
    entryPoint = ["/bin/bash", "-c"]
    command    = [file("${path.module}/../../aws/fargate-entrypoint.sh"), "--", file("${path.module}/../../aws/start-service.sh"), "java", "-jar", "/app/app.jar"]
    environment = [for key, value in merge(local.runtime_environment[container_name], container_name == "payment-simulator" ? {} : contains(keys(local.runtime_secret_environment), container_name) ? { CONFIGTREE_MAPPING = jsonencode(local.runtime_secret_environment[container_name]) } : {}) : { name = key, value = value }]
    secrets = [for key, arn in (container_name == "payment-simulator" ? try(var.runtime_secret_arns["payment-simulator"], {}) : try(var.runtime_secret_arns[container_name], {})) : { name = container_name == "payment-simulator" ? key : local.runtime_secret_environment[container_name][key], valueFrom = arn }]
    portMappings = [{ containerPort = container_name == "payment-simulator" ? 8089 : local.application_services[each.key].port, protocol = "tcp" }]
    stopTimeout = 60
    healthCheck = { command = ["CMD-SHELL", container_name == "payment-simulator" ? "curl -fsS http://127.0.0.1:8089/__sim/health || exit 1" : "curl -fsS http://127.0.0.1:${local.application_services[each.key].port}/actuator/health || exit 1"], interval = 10, timeout = 3, retries = 3, startPeriod = container_name == "payment-simulator" ? 30 : (contains(["payment-service", "finance-service", "notification-service"], each.key) ? 120 : 60) }
    logConfiguration = { logDriver = "awslogs", options = { awslogs-group = aws_cloudwatch_log_group.service[container_name].name, awslogs-region = local.region, awslogs-stream-prefix = "ecs" } }
  }])
  lifecycle {
    precondition {
      condition = local.required_runtime_secrets_valid && local.provider_secret_arns_aligned && local.bootstrap_password_arns_aligned && length(var.rds_ca_bundle_pem) > 0 && var.bootstrap_image_digest != null && length(var.image_digests) == 10
      error_message = "Application rollout requires exact canonical secret ARN keys, aligned provider secrets, separate simulator database credentials, public RDS CA PEM and immutable image digests."
    }
  }
}
resource "aws_ecs_service" "application" {
  for_each                           = local.enable_ecs ? local.application_services : {}
  name                               = each.key
  cluster                            = aws_ecs_cluster.main.id
  task_definition                    = aws_ecs_task_definition.application[each.key].arn
  health_check_grace_period_seconds  = contains(["public", "cloudfront", "api_gateway"], var.access_mode) && (each.key == "gateway-service" || each.key == "payment-service") ? 180 : null
  desired_count                      = 0
  launch_type                        = "FARGATE"
  platform_version                   = "1.4.0"
  deployment_minimum_healthy_percent = each.key == "payment-service" ? 0 : 100
  deployment_maximum_percent         = each.key == "payment-service" ? 100 : 200
  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
  network_configuration {
    subnets          = [for subnet in aws_subnet.public : subnet.id]
    security_groups  = [aws_security_group.task[each.key].id]
    assign_public_ip = true
  }
  dynamic "load_balancer" {
    for_each = contains(["public", "cloudfront", "api_gateway"], var.access_mode) && (each.key == "gateway-service" || each.key == "payment-service") ? [1] : []
    content {
      target_group_arn = each.key == "gateway-service" ? aws_lb_target_group.gateway[0].arn : aws_lb_target_group.simulator[0].arn
      container_name   = each.key == "gateway-service" ? "gateway-service" : "payment-simulator"
      container_port   = each.key == "gateway-service" ? 8081 : 8089
    }
  }
  service_registries {
    registry_arn = aws_service_discovery_service.application[each.key].arn
  }
  depends_on = [aws_lb_listener_rule.maintenance, aws_lb_listener_rule.api, aws_lb_listener_rule.pay_get, aws_lb_listener_rule.pay_post, aws_lb_listener_rule.cloudfront_maintenance, aws_lb_listener_rule.cloudfront_api, aws_lb_listener_rule.cloudfront_pay_get, aws_lb_listener_rule.cloudfront_pay_post, aws_cloudfront_vpc_origin.edge, aws_apigatewayv2_vpc_link.edge, aws_apigatewayv2_stage.edge]
  lifecycle { ignore_changes = [desired_count] }
}
