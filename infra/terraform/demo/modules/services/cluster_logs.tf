# ECS Cluster and KMS-encrypted CloudWatch Log Groups.
# Log group paths follow /<project_name>/<environment>/<service>, matching the
# kms:EncryptionContext:aws:logs:arn condition in infra/terraform/persistent/kms.tf.

locals {
  logged_workloads = toset([
    "web",
    "core-api",
    "keycloak",
    "analytics-worker",
    "db-init",
    "demo-runner",
    "otel-collector",
  ])
}

resource "aws_ecs_cluster" "main" {
  name = "${var.name_prefix}-cluster"

  setting {
    name  = "containerInsights"
    value = var.enable_container_insights ? "enabled" : "disabled"
  }
}

resource "aws_ecs_cluster_capacity_providers" "main" {
  cluster_name       = aws_ecs_cluster.main.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
  }
}

resource "aws_cloudwatch_log_group" "service" {
  for_each = local.logged_workloads

  name              = "/${var.project_name}/${var.environment}/${each.key}"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.kms_key_arn
}

# Attached ONLY when an operator explicitly enables ECS Exec (enable_execute_command = true) for
# kcadm.sh password setup or cross-task port-8081 verification; absent under the default false setting.
resource "aws_iam_role_policy" "ecs_exec_ssm" {
  for_each = var.enable_execute_command ? toset(["web", "core-api", "keycloak", "analytics-worker"]) : toset([])

  name = "ecs-exec-ssm-messages"
  role = element(split("/", var.task_role_arns[each.key]), length(split("/", var.task_role_arns[each.key])) - 1)
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowEcsExecSessionManagerChannels"
        Effect = "Allow"
        Action = [
          "ssmmessages:CreateControlChannel",
          "ssmmessages:CreateDataChannel",
          "ssmmessages:OpenControlChannel",
          "ssmmessages:OpenDataChannel",
        ]
        Resource = "*"
      }
    ]
  })
}
