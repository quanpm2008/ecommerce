locals {
  frontend_publisher_github_oidc_url = "https://token.actions.githubusercontent.com"
  # GitHub's immutable subject includes both owner and repository IDs.
  frontend_publisher_github_subject = "repo:quanpm2008@160835434/ecommerce-frontend@1434586768:ref:refs/heads/main"
}

resource "aws_iam_openid_connect_provider" "github_actions" {
  count = var.access_mode == "cloudfront" ? 1 : 0

  url            = local.frontend_publisher_github_oidc_url
  client_id_list = ["sts.amazonaws.com"]
}

resource "aws_iam_role" "frontend_publisher" {
  count = var.access_mode == "cloudfront" ? 1 : 0

  name = "ecommerce-cloud-course-frontend-publisher"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Principal = {
        Federated = aws_iam_openid_connect_provider.github_actions[0].arn
      }
      Action = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
          "token.actions.githubusercontent.com:sub" = local.frontend_publisher_github_subject
        }
      }
    }]
  })
}

resource "aws_iam_role_policy" "frontend_publisher" {
  count = var.access_mode == "cloudfront" ? 1 : 0

  name = "publish-frontend"
  role = aws_iam_role.frontend_publisher[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "ListFrontendBucket"
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.frontend[0].arn
      },
      {
        Sid      = "UploadFrontendObjects"
        Effect   = "Allow"
        Action   = ["s3:PutObject"]
        Resource = "${aws_s3_bucket.frontend[0].arn}/*"
      },
      {
        Sid      = "InvalidateFrontendDistribution"
        Effect   = "Allow"
        Action   = ["cloudfront:CreateInvalidation", "cloudfront:GetInvalidation"]
        Resource = aws_cloudfront_distribution.edge[0].arn
      }
    ]
  })
}
