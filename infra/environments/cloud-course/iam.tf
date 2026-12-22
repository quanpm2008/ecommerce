resource "aws_iam_role" "host" {
  for_each           = local.hosts
  name               = "${local.name}-${each.key}"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Principal = { Service = "ec2.amazonaws.com" }, Action = "sts:AssumeRole" }] })
}
resource "aws_iam_instance_profile" "host" {
  for_each = local.hosts
  name     = "${local.name}-${each.key}"
  role     = aws_iam_role.host[each.key].name
}
resource "aws_iam_role_policy" "runtime" {
  for_each = local.hosts
  name     = "host-runtime"
  role     = aws_iam_role.host[each.key].id
  policy = jsonencode({ Version = "2012-10-17", Statement = concat([
    { Sid = "AgentControl", Effect = "Allow", Action = ["ssm:DescribeAssociation", "ssm:GetDeployablePatchSnapshotForInstance", "ssm:GetDocument", "ssm:DescribeDocument", "ssm:GetManifest", "ssm:ListAssociations", "ssm:ListInstanceAssociations", "ssm:PutInventory", "ssm:PutComplianceItems", "ssm:PutConfigurePackageResult", "ssm:UpdateAssociationStatus", "ssm:UpdateInstanceAssociationStatus", "ssm:UpdateInstanceInformation", "ssmmessages:CreateControlChannel", "ssmmessages:CreateDataChannel", "ssmmessages:OpenControlChannel", "ssmmessages:OpenDataChannel", "ec2messages:AcknowledgeMessage", "ec2messages:DeleteMessage", "ec2messages:FailMessage", "ec2messages:GetEndpoint", "ec2messages:GetMessages", "ec2messages:SendReply"], Resource = "*" },
    { Sid = "OwnRuntimeParameters", Effect = "Allow", Action = ["ssm:GetParameter", "ssm:GetParameters", "ssm:GetParametersByPath"], Resource = "arn:aws:ssm:${local.region}:${var.aws_account_id}:parameter/ecommerce/cloud-course/${each.key}/*" },
    { Sid = "Metrics", Effect = "Allow", Action = ["cloudwatch:PutMetricData"], Resource = "*", Condition = { StringEquals = { "cloudwatch:namespace" = "CWAgent" } } },
    { Sid = "DescribeMetricDimensions", Effect = "Allow", Action = ["ec2:DescribeTags", "ec2:DescribeVolumes"], Resource = "*" },
    { Sid = "ReadReleaseArtifacts", Effect = "Allow", Action = ["s3:GetObject"], Resource = ["${aws_s3_bucket.artifacts.arn}/releases/*", "${aws_s3_bucket.artifacts.arn}/runtime/${each.key}/*", "${aws_s3_bucket.artifacts.arn}/bootstrap/*"] },
    { Sid = "NeverAccessTerraformState", Effect = "Deny", Action = "s3:*", Resource = ["arn:aws:s3:::${local.state_bucket}", "arn:aws:s3:::${local.state_bucket}/*"] }
    ], [for statement in [
      { Sid = "EcrAuthentication", Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*" },
      { Sid = "PullOwnImages", Effect = "Allow", Action = ["ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer", "ecr:BatchGetImage"], Resource = [for service in local.host_services[each.key] : aws_ecr_repository.service[service].arn] }
  ] : statement if length(local.host_services[each.key]) > 0]) })
}
# Owner approved bucket-level listing on 2026-12-02 to retain HeadBucket.
# Object access remains scoped; C/D receive no media permissions.
resource "aws_iam_role_policy" "media" {
  for_each = var.retain_legacy_app_hosts ? { a = ["avatars/*"], b = ["tmp/product_media/*", "tmp/review_media/*"] } : {}
  name     = "media-prefix-objects"
  role     = aws_iam_role.host[each.key].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Sid = "HeadAndListMediaBucket", Effect = "Allow", Action = ["s3:ListBucket"], Resource = aws_s3_bucket.media.arn },
    { Sid = "OwnMediaObjects", Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = [for prefix in each.value : "${aws_s3_bucket.media.arn}/${prefix}"] }
  ] })
}
