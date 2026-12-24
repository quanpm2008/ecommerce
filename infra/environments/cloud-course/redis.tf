variable "redis_credential_version" {
  description = "Opt in after cost approval and provisioning the two SSM SecureStrings. Increment when rotating credentials."
  type        = number
  default     = 0
  validation {
    condition     = var.redis_credential_version >= 0 && floor(var.redis_credential_version) == var.redis_credential_version
    error_message = "Use zero to disable Redis or a positive integer for the credential generation."
  }
}

locals {
  redis_enabled = var.redis_credential_version > 0
  redis_clients = local.redis_enabled ? {
    identity-service = "~ecommerce:identity:regions:v1:* -@all"
    product-service  = "~ecommerce:product:categories:v1 ~ecommerce:product:seller-display:v1:* -@all +mget"
  } : {}
  redis_parameters = { for service in keys(local.redis_clients) : service => "/ecommerce/cloud-course/services/${service}/spring.data.redis.password" }
  redis_secret_arns = { for service, path in local.redis_parameters : service => "arn:aws:ssm:${local.region}:${var.aws_account_id}:parameter${path}" }
}

variable "redis_passwords" {
  description = "Values of the two service SecureStrings, supplied only at plan/apply time."
  type        = map(string)
  ephemeral   = true
  sensitive   = true
  default     = {}
  validation {
    condition = var.redis_credential_version == 0 || (
      toset(keys(var.redis_passwords)) == toset(["identity-service", "product-service"]) &&
      length(distinct(values(var.redis_passwords))) == 2 &&
      alltrue([for password in values(var.redis_passwords) : can(regex("^[a-zA-Z0-9]{32,128}$", password))])
    )
    error_message = "Supply distinct 32–128 character alphanumeric Redis passwords for Product and Identity."
  }
}

resource "aws_elasticache_user" "redis" {
  for_each             = local.redis_clients
  user_id              = "${local.name}-${each.key}"
  user_name            = each.key
  engine               = "redis"
  access_string        = "on ${each.value} +get +set +del +ping +hello +client|setname"
  passwords_wo         = var.redis_passwords[each.key]
  passwords_wo_version = var.redis_credential_version
}

resource "aws_elasticache_user" "disabled_default" {
  count                = local.redis_enabled ? 1 : 0
  user_id              = "${local.name}-disabled"
  user_name            = "default"
  engine               = "redis"
  access_string        = "off -@all"
  no_password_required = true
}

resource "aws_elasticache_user_group" "redis" {
  count         = local.redis_enabled ? 1 : 0
  engine        = "redis"
  user_group_id = "${local.name}-redis"
  user_ids      = concat([aws_elasticache_user.disabled_default[0].user_id], [for user in aws_elasticache_user.redis : user.user_id])
}

resource "aws_elasticache_subnet_group" "redis" {
  count      = local.redis_enabled ? 1 : 0
  name       = "${local.name}-redis"
  subnet_ids = [for subnet in aws_subnet.database : subnet.id]
}

resource "aws_security_group" "redis" {
  count  = local.redis_enabled ? 1 : 0
  name   = "${local.name}-redis"
  vpc_id = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "redis" {
  for_each                     = local.redis_clients
  security_group_id            = aws_security_group.redis[0].id
  referenced_security_group_id = aws_security_group.task[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
}

resource "aws_vpc_security_group_egress_rule" "redis" {
  for_each                     = local.redis_clients
  security_group_id            = aws_security_group.task[each.key].id
  referenced_security_group_id = aws_security_group.redis[0].id
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
}

resource "aws_elasticache_replication_group" "redis" {
  count                      = local.redis_enabled ? 1 : 0
  replication_group_id       = "${local.name}-redis"
  description                = "Disposable public reference data"
  engine                     = "redis"
  engine_version             = "7.1"
  node_type                  = "cache.t4g.micro"
  num_cache_clusters         = 1
  at_rest_encryption_enabled = true
  transit_encryption_enabled = true
  transit_encryption_mode    = "required"
  user_group_ids             = [aws_elasticache_user_group.redis[0].user_group_id]
  subnet_group_name          = aws_elasticache_subnet_group.redis[0].name
  security_group_ids         = [aws_security_group.redis[0].id]
}
