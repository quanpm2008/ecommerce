resource "aws_s3_bucket" "frontend" {
  count  = var.access_mode == "cloudfront" ? 1 : 0
  bucket = "ecommerce-frontend-${var.aws_account_id}-${local.region}"
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_public_access_block" "frontend" {
  count                   = length(aws_s3_bucket.frontend)
  bucket                  = aws_s3_bucket.frontend[count.index].id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_versioning" "frontend" {
  count  = length(aws_s3_bucket.frontend)
  bucket = aws_s3_bucket.frontend[count.index].id
  versioning_configuration { status = "Enabled" }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "frontend" {
  count  = length(aws_s3_bucket.frontend)
  bucket = aws_s3_bucket.frontend[count.index].id
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
}

resource "aws_s3_bucket_policy" "frontend" {
  count  = length(aws_s3_bucket.frontend)
  bucket = aws_s3_bucket.frontend[count.index].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "DenyInsecureTransport"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:*"
        Resource  = [aws_s3_bucket.frontend[count.index].arn, "${aws_s3_bucket.frontend[count.index].arn}/*"]
        Condition = { Bool = { "aws:SecureTransport" = "false" } }
      },
      {
        Sid       = "ReadFromStorefrontOnly"
        Effect    = "Allow"
        Principal = { Service = "cloudfront.amazonaws.com" }
        Action    = "s3:GetObject"
        Resource  = "${aws_s3_bucket.frontend[count.index].arn}/*"
        Condition = { StringEquals = { "AWS:SourceArn" = aws_cloudfront_distribution.edge[count.index].arn } }
      }
    ]
  })
  depends_on = [aws_s3_bucket_public_access_block.frontend]
}

resource "aws_cloudfront_origin_access_control" "frontend" {
  count                             = length(aws_s3_bucket.frontend)
  name                              = "${local.name}-frontend"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

resource "aws_cloudfront_function" "frontend" {
  count   = length(aws_s3_bucket.frontend)
  name    = "${local.name}-spa"
  runtime = "cloudfront-js-2.0"
  comment = "Route SPA navigation to index.html without masking API or payment responses"
  publish = true
  code    = file("${path.module}/templates/frontend.js")
}
