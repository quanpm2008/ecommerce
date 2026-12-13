
variable "access_mode" {
  type        = string
  default     = "public"
  description = "Public ALB, CloudFront via private ALB, API Gateway, or private SSM tunnel."
  validation {
    condition     = contains(["public", "ssm", "cloudfront", "api_gateway"], var.access_mode)
    error_message = "access_mode must be public, ssm, cloudfront, or api_gateway."
}
}
variable "aws_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.aws_account_id))
    error_message = "Set the verified 12-digit target AWS account; do not use root credentials."
  }
}
variable "operator_profile" {
  type        = string
  default     = null
  description = "Optional local AWS CLI profile; CI should use its approved assumed role. Backend authentication is configured separately."
}
variable "project_end_at" {
  type = string
  validation {
    condition     = can(regex("Z$", var.project_end_at)) && can(formatdate("YYYY", var.project_end_at))
    error_message = "Set the approved project end as a valid UTC RFC3339 timestamp ending Z."
  }
}
variable "domain_name" {
  type     = string
  default  = null
  nullable = true
  validation {
    condition     = contains(["ssm", "cloudfront", "api_gateway"], var.access_mode) ? var.domain_name == null : (var.domain_name != null && can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.domain_name)) && !endswith(var.domain_name, ".localhost") && var.domain_name != "localhost")
    error_message = "Public ALB mode requires an owned lowercase DNS domain; SSM, CloudFront and API Gateway modes require null."
}
}
variable "frontend_origin" {
  type     = string
  default  = null
  nullable = true
  validation {
    condition     = contains(["ssm", "api_gateway"], var.access_mode) ? var.frontend_origin == null : (var.access_mode == "cloudfront" ? var.frontend_origin == null || can(regex("^https://[a-z0-9.-]+$", var.frontend_origin)) : (var.frontend_origin != null && can(regex("^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:443)?$", var.frontend_origin)) && !strcontains(var.frontend_origin, "localhost")))
    error_message = "Public ALB mode requires an HTTPS frontend origin; SSM and API Gateway require null; CloudFront accepts null or an HTTPS origin."
}
}
variable "contact_email" {
  type = string
  validation {
    condition     = can(regex("^[^ @]+@[^ @]+\\.[^ @]+$", var.contact_email))
    error_message = "Set the operator email for SNS confirmation and budget alerts."
  }
}
variable "image_release" {
  type = string
  validation {
    condition     = can(regex("^[0-9a-f]{40}$", var.image_release))
    error_message = "Set the release commit SHA; deployment must additionally resolve immutable ECR digests."
  }
}
variable "ubuntu_ami_id" {
  type        = string
  description = "Pin the verified Canonical Ubuntu 24.04 LTS x86_64 AMI in Singapore; resolve from the official public SSM parameter before the approved live plan."
  validation {
    condition     = can(regex("^ami-[0-9a-f]{17}$", var.ubuntu_ami_id))
    error_message = "Supply a verified pinned Ubuntu AMI ID, not a changing latest lookup."
  }
}
variable "postgres_engine_version" {
  type        = string
  description = "Exact PostgreSQL16 minor verified available in Singapore; no guessed live default."
  validation {
    condition     = can(regex("^16\\.[0-9]+$", var.postgres_engine_version))
    error_message = "Pin an available PostgreSQL16 minor after checking the AWS engine-version API."
  }
}
variable "final_snapshot_identifier" {
  type = string
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{0,62}$", var.final_snapshot_identifier)) && !endswith(var.final_snapshot_identifier, "-") && !strcontains(var.final_snapshot_identifier, "--")
    error_message = "Set a unique valid final snapshot identifier; teardown must preserve a final snapshot."
  }
}
variable "forecast_total_usd" {
  type        = number
  description = "Operator-reviewed all-in forecast; must be <=150 USD and retain 50 USD reserve."
  validation {
    condition     = var.forecast_total_usd > 0 && var.forecast_total_usd <= 150
    error_message = "Forecast must be positive and <=150 USD."
  }
}
variable "project_start_at" {
  type        = string
  description = "Approved UTC project start; total-project budget period."
  validation {
    condition     = can(regex("Z$", var.project_start_at)) && try(timecmp(var.project_start_at, var.project_end_at) < 0, false)
    error_message = "Set a UTC project start before project_end_at."
  }
}
variable "enable_applications" {
  type        = bool
  default     = false
  description = "Enable ECS task definitions/services only after immutable application and bootstrap image digests and secret ARNs are available."
}
variable "enable_observability" {
  type        = bool
  default     = false
  description = "Enable Application Signals and X-Ray for all nine Spring ECS services."
}
variable "observability_image_digests" {
  type        = map(string)
  default     = {}
  description = "Immutable sanitizer and cwagent image digests, separate from application images."
  validation {
    condition = (!var.enable_observability || var.enable_applications) && (
      (!var.enable_observability && length(var.observability_image_digests) == 0) ||
      (toset(keys(var.observability_image_digests)) == toset(["sanitizer", "cwagent"]) &&
      alltrue([for digest in values(var.observability_image_digests) : can(regex("^sha256:[0-9a-f]{64}$", digest))]))
    )
    error_message = "Observability requires applications and exactly two immutable sanitizer/cwagent digests."
  }
}
variable "image_digests" {
  type        = map(string)
  default     = {}
  description = "Immutable sha256 digests, keyed by the nine task service keys plus payment-simulator."
  validation {
    condition = (length(var.image_digests) == 0 && !var.enable_applications) || (
      toset(keys(var.image_digests)) == toset(["discovery-service", "gateway-service", "identity-service", "product-service", "cart-service", "order-service", "payment-service", "payment-simulator", "finance-service", "notification-service"]) &&
      alltrue([for digest in values(var.image_digests) : can(regex("^sha256:[0-9a-f]{64}$", digest))]) &&
      (!var.enable_applications || length(var.image_digests) == 10)
    )
    error_message = "When enabled, provide exactly ten immutable sha256 digests keyed by application container."
  }
}
variable "bootstrap_image_digest" {
  type        = string
  default     = null
  description = "Immutable digest for the one-off database bootstrap image."
  validation {
    condition     = (!var.enable_applications || var.bootstrap_image_digest != null) && (var.bootstrap_image_digest == null || can(regex("^sha256:[0-9a-f]{64}$", var.bootstrap_image_digest)))
    error_message = "Bootstrap image digest must be sha256 followed by 64 lowercase hex digits."
  }
}
variable "runtime_secret_arns" {
  type        = map(map(string))
  default     = {}
  description = "SecureString parameter ARNs only, keyed by task container and canonical property."
  validation {
    condition = (length(var.runtime_secret_arns) == 0 && !var.enable_applications) || (
      toset(keys(var.runtime_secret_arns)) == toset(["identity-service", "product-service", "cart-service", "order-service", "payment-service", "finance-service", "notification-service", "payment-simulator"]) &&
      alltrue(flatten([for secrets in values(var.runtime_secret_arns) : [for arn in values(secrets) : startswith(arn, "arn:aws:ssm:ap-southeast-1:${var.aws_account_id}:parameter/ecommerce/cloud-course/services/")]])) &&
      (!var.enable_applications || length(var.runtime_secret_arns) == 8)
    )
    error_message = "Provide complete scoped SecureString ARNs for all eight runtime containers when applications are enabled."
  }
}
variable "rds_ca_bundle_pem" {
  type        = string
  default     = ""
  description = "Public RDS CA bundle PEM from the official AWS trust store."
  validation {
    condition     = !var.enable_applications || (strcontains(var.rds_ca_bundle_pem, "-----BEGIN CERTIFICATE-----") && strcontains(var.rds_ca_bundle_pem, "-----END CERTIFICATE-----"))
    error_message = "Application task definitions require the public RDS trust bundle in PEM form."
  }
}
variable "bootstrap_runtime_secret_arns" {
  type        = map(string)
  default     = {}
  description = "SSM SecureString parameter ARNs keyed by the eight database roles, never secret values."
  validation {
    condition = (length(var.bootstrap_runtime_secret_arns) == 0 || (
      toset(keys(var.bootstrap_runtime_secret_arns)) == toset(["identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "simulator_app"]) &&
      length(toset(values(var.bootstrap_runtime_secret_arns))) == 8 &&
      alltrue([for arn in values(var.bootstrap_runtime_secret_arns) : can(regex("^arn:aws:ssm:ap-southeast-1:[0-9]{12}:parameter/ecommerce/cloud-course/services/", arn))])
    )) && (!var.enable_applications || length(var.bootstrap_runtime_secret_arns) == 8)
    error_message = "When applications are enabled, provide eight distinct scoped SSM parameter ARNs keyed by database role."
  }
}
variable "bootstrap_image_repository_url" {
  type        = string
  default     = null
  description = "Optional bootstrap ECR repository URL supplied by the bootstrap slice."
}
variable "runtime_kms_key_arn" {
  type        = string
  default     = null
  description = "Optional customer-managed KMS key ARN for runtime SecureString parameters."
}
variable "bootstrap_ssm_kms_key_arn" {
  type        = string
  default     = null
  description = "Optional customer-managed KMS key ARN for bootstrap password parameters."
}
variable "bootstrap_secretsmanager_kms_key_arn" {
  type        = string
  default     = null
  description = "Optional customer-managed KMS key ARN encrypting the RDS master secret."
}
variable "retain_legacy_app_hosts" {
  type        = bool
  description = "Keep legacy A/B/C EC2 identities through the ECS cutover until separately approved retirement."
}
variable "retain_legacy_simulator_volume" {
  type        = bool
  description = "Retain the old simulator EBS volume protected and unattached during cutover."
}