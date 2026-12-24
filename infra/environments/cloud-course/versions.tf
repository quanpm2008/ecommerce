terraform {
  required_version = ">= 1.11, < 2.0"
  required_providers {
    aws     = { source = "hashicorp/aws", version = "~> 6.0" }
    archive = { source = "hashicorp/archive", version = "~> 2.7" }
  }
  backend "s3" {}
}

provider "aws" {
  region              = "ap-southeast-1"
  profile             = var.operator_profile
  allowed_account_ids = [var.aws_account_id]
  default_tags { tags = local.tags }
}
