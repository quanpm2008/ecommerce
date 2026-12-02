terraform {
  required_version = ">= 1.10, < 2.0"
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 6.0" }
  }
  backend "s3" {}
}

provider "aws" {
  region              = "ap-southeast-1"
  profile             = var.operator_profile
  allowed_account_ids = [var.aws_account_id]
  default_tags { tags = local.tags }
}
