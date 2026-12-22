resource "aws_s3_bucket" "media" {
  bucket        = "ecommerce-media-${var.aws_account_id}-${local.region}"
  force_destroy = false
  lifecycle { prevent_destroy = true }
}
resource "aws_s3_bucket" "artifacts" {
  bucket        = "ecommerce-artifacts-${var.aws_account_id}-${local.region}"
  force_destroy = false
  lifecycle { prevent_destroy = true }
}
locals { buckets = { media = aws_s3_bucket.media.id, artifacts = aws_s3_bucket.artifacts.id } }
resource "aws_s3_bucket_public_access_block" "private" {
  for_each                = local.buckets
  bucket                  = each.value
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}
resource "aws_s3_bucket_versioning" "enabled" {
  for_each = local.buckets
  bucket   = each.value
  versioning_configuration { status = "Enabled" }
}
resource "aws_s3_bucket_server_side_encryption_configuration" "encrypted" {
  for_each = local.buckets
  bucket   = each.value
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
}
locals {
  # Existing media OAC is independent of the API edge and survives mode changes.
  media_distributions = {
    "682872380618" = "EOV1ZC7UPQ6M3"
  }
}
resource "aws_s3_bucket_policy" "tls" {
  for_each = local.buckets
  bucket   = each.value
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([{
      Sid       = "DenyInsecureTransport", Effect = "Deny", Principal = "*", Action = "s3:*",
      Resource  = ["arn:aws:s3:::${each.value}", "arn:aws:s3:::${each.value}/*"],
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
      }], [for account, distribution in local.media_distributions : {
      Sid       = "AllowCloudFrontServicePrincipal"
      Effect    = "Allow"
      Principal = { Service = "cloudfront.amazonaws.com" }
      Action    = "s3:GetObject"
      Resource  = "arn:aws:s3:::${each.value}/*"
      Condition = { ArnLike = { "AWS:SourceArn" = "arn:aws:cloudfront::${account}:distribution/${distribution}" } }
    } if each.key == "media" && account == var.aws_account_id])
  })
}
resource "aws_s3_bucket_cors_configuration" "media" {
  bucket = aws_s3_bucket.media.id
  cors_rule {
    allowed_headers = ["Content-Type", "x-amz-checksum-*", "x-amz-sdk-checksum-algorithm"]
    allowed_methods = ["GET", "PUT", "HEAD"]
    allowed_origins = [local.frontend_origin]
    expose_headers  = ["ETag"]
    max_age_seconds = 3600
  }
}
resource "aws_ebs_volume" "data" {
  for_each          = local.data_disks
  availability_zone = local.azs[0]
  size              = each.value.gib
  type              = "gp3"
  encrypted         = true
  tags              = { Name = "${local.name}-${each.key}-data" }
  lifecycle { prevent_destroy = true }
}
resource "aws_db_subnet_group" "main" {
  name       = local.name
  subnet_ids = [for subnet in aws_subnet.database : subnet.id]
}
resource "aws_db_parameter_group" "main" {
  name   = "${local.name}-postgres16"
  family = "postgres16"
  parameter {
    name  = "rds.force_ssl"
    value = "1"
    apply_method = "pending-reboot"
  }
}
data "aws_rds_engine_version" "pinned" {
  engine  = "postgres"
  version = var.postgres_engine_version
}
resource "aws_db_instance" "main" {
  identifier                  = local.name
  engine                      = "postgres"
  engine_version              = data.aws_rds_engine_version.pinned.version
  auto_minor_version_upgrade  = false
  allow_major_version_upgrade = false
  instance_class              = "db.t4g.small"
  allocated_storage           = 20
  storage_type                = "gp3"
  storage_encrypted           = true
  db_name                     = "ecommerce"
  username                    = "ecommerce_admin"
  manage_master_user_password = true
  multi_az                    = false
  availability_zone           = local.azs[0]
  db_subnet_group_name        = aws_db_subnet_group.main.name
  vpc_security_group_ids      = [aws_security_group.database.id]
  parameter_group_name        = aws_db_parameter_group.main.name
  publicly_accessible         = false
  backup_retention_period     = 7
  delete_automated_backups    = false
  deletion_protection         = true
  skip_final_snapshot         = false
  final_snapshot_identifier   = var.final_snapshot_identifier
  copy_tags_to_snapshot       = true
  lifecycle { prevent_destroy = true }
}
resource "aws_ecr_repository" "service" {
  for_each             = local.repositories
  name                 = "ecommerce/cloud-course/${each.value}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = false
  image_scanning_configuration { scan_on_push = true }
  encryption_configuration { encryption_type = "AES256" }
}
resource "aws_ecr_lifecycle_policy" "untagged" {
  for_each   = aws_ecr_repository.service
  repository = each.value.name
  policy     = jsonencode({ rules = [{ rulePriority = 1, description = "Only untagged images older than seven days; tagged release cleanup is guarded by release script", selection = { tagStatus = "untagged", countType = "sinceImagePushed", countUnit = "days", countNumber = 7 }, action = { type = "expire" } }] })
}
