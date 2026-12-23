resource "aws_iam_role" "bootstrap_execution" {
  name = "${local.name}-bootstrap-execution"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Principal = { Service = "ecs-tasks.amazonaws.com" }, Action = "sts:AssumeRole", Condition = { StringEquals = { "aws:SourceAccount" = var.aws_account_id }, ArnLike = { "aws:SourceArn" = "arn:aws:ecs:${local.region}:${var.aws_account_id}:*" } } }] })
}
resource "aws_iam_policy" "bootstrap_execution" {
  name = "${local.name}-bootstrap-execution"
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*" },
    { Effect = "Allow", Action = ["ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer", "ecr:BatchGetImage"], Resource = aws_ecr_repository.bootstrap.arn },
    { Sid = "NeverAccessTerraformState", Effect = "Deny", Action = "s3:*", Resource = ["arn:aws:s3:::${local.state_bucket}", "arn:aws:s3:::${local.state_bucket}/*"] }
  ] })
}
resource "aws_iam_role_policy_attachment" "bootstrap_execution" {
  role       = aws_iam_role.bootstrap_execution.name
  policy_arn = aws_iam_policy.bootstrap_execution.arn
}
resource "aws_iam_role" "bootstrap_task" {
  name = "${local.name}-bootstrap-task"
  assume_role_policy = aws_iam_role.bootstrap_execution.assume_role_policy
}
resource "aws_iam_role_policy" "bootstrap_task" {
  name = "bootstrap-only-database-credentials"
  role = aws_iam_role.bootstrap_task.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [
        { Sid = "ReadDatabaseMaster", Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = aws_db_instance.main.master_user_secret[0].secret_arn },
        { Sid = "NeverAccessTerraformState", Effect = "Deny", Action = "s3:*", Resource = ["arn:aws:s3:::${local.state_bucket}", "arn:aws:s3:::${local.state_bucket}/*"] }
      ],
      length(var.bootstrap_runtime_secret_arns) == 0 ? [] : [
        { Sid = "ReadBootstrapPasswords", Effect = "Allow", Action = ["ssm:GetParameters"], Resource = values(var.bootstrap_runtime_secret_arns) }
      ],
      var.bootstrap_ssm_kms_key_arn == null || length(var.bootstrap_runtime_secret_arns) == 0 ? [] : [
        { Sid = "DecryptBootstrapParameters", Effect = "Allow", Action = ["kms:Decrypt"], Resource = var.bootstrap_ssm_kms_key_arn, Condition = { StringEquals = { "kms:ViaService" = "ssm.${local.region}.amazonaws.com" }, "ForAnyValue:StringLike" = { "kms:EncryptionContext:PARAMETER_ARN" = values(var.bootstrap_runtime_secret_arns) } } }
      ],
      var.bootstrap_secretsmanager_kms_key_arn == null ? [] : [
        { Sid = "DecryptDatabaseMasterSecret", Effect = "Allow", Action = ["kms:Decrypt"], Resource = var.bootstrap_secretsmanager_kms_key_arn, Condition = { StringEquals = { "kms:ViaService" = "secretsmanager.${local.region}.amazonaws.com", "kms:EncryptionContext:SecretARN" = aws_db_instance.main.master_user_secret[0].secret_arn } } }
      ]
    )
  })
}
resource "aws_cloudwatch_log_group" "bootstrap" {
  name              = "/ecommerce/cloud-course/deployment-bootstrap"
  retention_in_days = 7
}
resource "aws_iam_role_policy" "bootstrap_logs" {
  name = "bootstrap-logs"
  role = aws_iam_role.bootstrap_execution.id
  policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "${aws_cloudwatch_log_group.bootstrap.arn}:*" }] })
}
resource "aws_ecs_task_definition" "bootstrap" {
  count                    = var.enable_applications ? 1 : 0
  family                   = "${local.name}-deployment-bootstrap"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = 512
  memory                   = 1024
  task_role_arn            = aws_iam_role.bootstrap_task.arn
  execution_role_arn       = aws_iam_role.bootstrap_execution.arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }
  container_definitions = jsonencode([{
    name      = "bootstrap"
    image     = "${aws_ecr_repository.bootstrap.repository_url}@${var.bootstrap_image_digest}"
    essential = true
    user      = "10001"
    command   = ["python3", "/app/bootstrap-db.py"]
    environment = [
      { name = "AWS_REGION", value = local.region },
      { name = "AWS_DEFAULT_REGION", value = local.region },
      { name = "RDS_HOST", value = aws_db_instance.main.address },
      { name = "RDS_CA_BUNDLE_BASE64", value = base64encode(var.rds_ca_bundle_pem) },
      { name = "MASTER_SECRET_ARN", value = aws_db_instance.main.master_user_secret[0].secret_arn },
      { name = "DB_PASSWORD_PARAMETER_ARNS", value = jsonencode(var.bootstrap_runtime_secret_arns) },
      { name = "DATABASE_NAME", value = "ecommerce" }
    ]
    logConfiguration = { logDriver = "awslogs", options = { awslogs-group = aws_cloudwatch_log_group.bootstrap.name, awslogs-region = local.region, awslogs-stream-prefix = "ecs" } }
    stopTimeout = 60
  }])
  lifecycle {
    precondition {
      condition = length(var.bootstrap_runtime_secret_arns) == 9 && toset(keys(var.bootstrap_runtime_secret_arns)) == toset(["identity_app", "product_app", "cart_app", "order_app", "payment_app", "finance_app", "notification_app", "simulator_app", "assistant_app"]) && alltrue([for arn in values(var.bootstrap_runtime_secret_arns) : can(regex("^arn:aws:ssm:ap-southeast-1:[0-9]{12}:parameter/", arn))]) && length(var.rds_ca_bundle_pem) > 0 && var.bootstrap_image_digest != null
      error_message = "Bootstrap task requires nine distinct DB-role SSM parameter ARNs, public RDS CA PEM and immutable image digest."
    }
  }
}
