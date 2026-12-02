terraform {
  required_version = ">= 1.10, < 2.0"
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 6.0" }
  }
}
variable "aws_account_id" {
  type = string
  validation {
    condition     = can(regex("^[0-9]{12}$", var.aws_account_id))
    error_message = "Supply the verified 12-digit target account."
  }
}
variable "operator_profile" {
  type    = string
  default = null
}
provider "aws" {
  region              = "ap-southeast-1"
  profile             = var.operator_profile
  allowed_account_ids = [var.aws_account_id]
}
locals {
  bucket    = "ecommerce-tfstate-${var.aws_account_id}-ap-southeast-1"
  state_key = "ecommerce/cloud-course/terraform.tfstate"
}
resource "aws_s3_bucket" "state" {
  bucket        = local.bucket
  force_destroy = false
  tags          = { Project = "ecommerce", Purpose = "terraform-state" }
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id
  versioning_configuration { status = "Enabled" }
}
resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
}
resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = aws_s3_bucket.state.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}
resource "aws_s3_bucket_policy" "state" {
  bucket = aws_s3_bucket.state.id
  policy = jsonencode({ Version = "2012-10-17", Statement = [{
    Effect = "Deny", Principal = "*", Action = "s3:*", Resource = [aws_s3_bucket.state.arn, "${aws_s3_bucket.state.arn}/*"], Condition = { Bool = { "aws:SecureTransport" = "false" } }
  }] })
}
output "backend_config" {
  value = { bucket = aws_s3_bucket.state.id, key = local.state_key, region = "ap-southeast-1", encrypt = true, use_lockfile = true }
}
# Attach only to the approved operator role, never to an EC2 runtime role.
output "operator_state_policy" {
  value = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = ["s3:ListBucket"], Resource = aws_s3_bucket.state.arn, Condition = { StringLike = { "s3:prefix" = [local.state_key, "${local.state_key}.tflock"] } } },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = "${aws_s3_bucket.state.arn}/${local.state_key}" },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"], Resource = "${aws_s3_bucket.state.arn}/${local.state_key}.tflock" }
  ] })
}
