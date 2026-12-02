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
  type = string
  validation {
    condition     = can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.domain_name)) && !endswith(var.domain_name, ".localhost") && var.domain_name != "localhost"
    error_message = "Set the purchased lowercase DNS domain, without scheme, wildcard or trailing dot."
  }
}
variable "frontend_origin" {
  type = string
  validation {
    condition     = can(regex("^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:443)?$", var.frontend_origin)) && !strcontains(var.frontend_origin, "localhost")
    error_message = "Set the real HTTPS frontend origin without path, credentials or wildcard."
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
    error_message = "Pin an available PostgreSQL16 minor, for example only after checking the AWS engine-version API."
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
  description = "Operator-reviewed ALL-IN forecast including ALB lifetime/LCU/IPv4, storage, domain and taxes; not just EC2 running hours. No live apply without cost approval."
  validation {
    condition     = var.forecast_total_usd > 0 && var.forecast_total_usd <= 150
    error_message = "PLAN cost gate: forecast must be positive and <=150 USD, keeping 50 USD reserve. Recalculate duration before apply."
  }
}
variable "project_start_at" {
  type        = string
  description = "Approved UTC project start; the 200 USD budget spans this whole period rather than resetting monthly."
  validation {
    condition     = can(regex("Z$", var.project_start_at)) && try(timecmp(var.project_start_at, var.project_end_at) < 0, false)
    error_message = "Set a UTC project start before project_end_at for the total-project budget."
  }
}
