mock_provider "aws" {}
variables { aws_account_id = "123456789012" }
run "private_state" {
  command = plan
  assert {
    condition     = aws_s3_bucket.state.bucket == "ecommerce-tfstate-123456789012-ap-southeast-1" && !aws_s3_bucket.state.force_destroy
    error_message = "State must be isolated by account/region and never force-destroyed (PLAN step4)."
  }
  assert {
    condition     = aws_s3_bucket_public_access_block.state.block_public_acls && aws_s3_bucket_public_access_block.state.block_public_policy && aws_s3_bucket_public_access_block.state.ignore_public_acls && aws_s3_bucket_public_access_block.state.restrict_public_buckets
    error_message = "State must block every public access mechanism."
  }
  assert {
    condition     = one(aws_s3_bucket_versioning.state.versioning_configuration).status == "Enabled" && one(one(aws_s3_bucket_server_side_encryption_configuration.state.rule).apply_server_side_encryption_by_default).sse_algorithm == "AES256"
    error_message = "State must preserve encrypted versions."
  }
  assert {
    condition     = output.backend_config.use_lockfile && output.backend_config.encrypt && output.backend_config.key == "ecommerce/cloud-course/terraform.tfstate"
    error_message = "Use the dedicated S3 state key with native conditional lockfile locking."
  }
}
run "reject_wrong_account" {
  command = plan
  variables { aws_account_id = "not-an-account" }
  expect_failures = [var.aws_account_id]
}
