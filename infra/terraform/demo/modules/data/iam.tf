# Least-privilege IAM Task Roles and per-service ECS Task Execution Roles.
#
# Task Roles (runtime AWS SDK access inside containers):
# - core-api: scoped S3 prefixes + explicit Deny Delete on reports/raw-archive/jobs, KMS
#   GenerateDataKey/Decrypt/DescribeKey, SQS GetQueueUrl on all 4 queues, Send/GetQueueAttributes
#   on analysis-requests (PR #6 keep-active poll), Consume+GetQueueAttributes on analysis-results,
#   and GetQueueAttributes on both DLQs.
# - analytics-worker: S3 jobs/* Get/Put + bucket s3:ListBucket WITHOUT s3:prefix condition
#   (required so GetObject on a missing results.json returns 404 NoSuchKey instead of 403),
#   KMS GenerateDataKey/Decrypt/DescribeKey, SQS GetQueueUrl on requests/results, Consume on
#   analysis-requests, and SendMessage on analysis-results.
# - web, keycloak, db-init, demo-runner: minimal ECS task roles with zero extra AWS API rights.
#
# Execution Roles (ECS agent image pull, logs, and scoped Secrets Manager injection):
# - Isolated per service so no service's ECS agent can read another service's secrets.

locals {
  ecs_tasks_only_trust = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowEcsTasksAssumeRole"
        Effect = "Allow"
        Principal = {
          Service = "ecs-tasks.amazonaws.com"
        }
        Action = "sts:AssumeRole"
      }
    ]
  })

  # Optional operator SSO role assumption strictly for live Step 3 IAM verification (empty by default).
  testable_task_trust = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [
        {
          Sid    = "AllowEcsTasksAssumeRole"
          Effect = "Allow"
          Principal = {
            Service = "ecs-tasks.amazonaws.com"
          }
          Action = "sts:AssumeRole"
        }
      ],
      length(var.allow_task_role_assumption_principal_arns) > 0 ? [
        {
          Sid    = "AllowExplicitOperatorVerificationAssumeRole"
          Effect = "Allow"
          Principal = {
            AWS = var.allow_task_role_assumption_principal_arns
          }
          Action = "sts:AssumeRole"
        }
      ] : []
    )
  })

  # --- core-api task role policies ---
  core_api_s3_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "AllowListAppBucket"
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.app.arn
      },
      {
        Sid      = "AllowReportsReadWrite"
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject"]
        Resource = "${aws_s3_bucket.app.arn}/reports/*"
      },
      {
        Sid      = "AllowMeterDropReadWriteDelete"
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
        Resource = "${aws_s3_bucket.app.arn}/meter-drop/*"
      },
      {
        Sid    = "AllowRawArchiveAndJobsReadWrite"
        Effect = "Allow"
        Action = ["s3:GetObject", "s3:PutObject"]
        Resource = [
          "${aws_s3_bucket.app.arn}/raw-archive/*",
          "${aws_s3_bucket.app.arn}/jobs/*",
        ]
      },
      {
        Sid    = "DenyImmutablePrefixDeletion"
        Effect = "Deny"
        Action = [
          "s3:DeleteObject",
          "s3:DeleteObjectVersion",
        ]
        Resource = [
          "${aws_s3_bucket.app.arn}/reports/*",
          "${aws_s3_bucket.app.arn}/raw-archive/*",
          "${aws_s3_bucket.app.arn}/jobs/*",
        ]
      }
    ]
  })

  core_api_kms_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowSharedKmsKey"
        Effect = "Allow"
        Action = [
          "kms:GenerateDataKey",
          "kms:Decrypt",
          "kms:DescribeKey",
        ]
        Resource = var.kms_key_arn
      }
    ]
  })

  core_api_sqs_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowGetQueueUrls"
        Effect = "Allow"
        Action = ["sqs:GetQueueUrl"]
        Resource = [
          aws_sqs_queue.analysis_requests.arn,
          aws_sqs_queue.analysis_results.arn,
          aws_sqs_queue.analysis_requests_dlq.arn,
          aws_sqs_queue.analysis_results_dlq.arn,
        ]
      },
      {
        Sid    = "AllowRequestsSendAndMetrics"
        Effect = "Allow"
        Action = [
          "sqs:SendMessage",
          "sqs:GetQueueAttributes",
        ]
        Resource = aws_sqs_queue.analysis_requests.arn
      },
      {
        Sid    = "AllowResultsConsume"
        Effect = "Allow"
        Action = [
          "sqs:ReceiveMessage",
          "sqs:DeleteMessage",
          "sqs:ChangeMessageVisibility",
          "sqs:GetQueueAttributes",
        ]
        Resource = aws_sqs_queue.analysis_results.arn
      },
      {
        Sid    = "AllowDlqMetrics"
        Effect = "Allow"
        Action = ["sqs:GetQueueAttributes"]
        Resource = [
          aws_sqs_queue.analysis_requests_dlq.arn,
          aws_sqs_queue.analysis_results_dlq.arn,
        ]
      }
    ]
  })

  # --- analytics-worker task role policies ---
  worker_s3_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        # Intentionally has NO s3:prefix condition: S3 evaluates bucket-level ListBucket without
        # s3:prefix when deciding whether GetObject on a missing key returns 404 NoSuchKey or 403.
        Sid      = "AllowListAppBucketWithoutPrefixCondition"
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.app.arn
      },
      {
        Sid      = "AllowJobsReadWrite"
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject"]
        Resource = "${aws_s3_bucket.app.arn}/jobs/*"
      }
    ]
  })

  worker_kms_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowSharedKmsKey"
        Effect = "Allow"
        Action = [
          "kms:GenerateDataKey",
          "kms:Decrypt",
          "kms:DescribeKey",
        ]
        Resource = var.kms_key_arn
      }
    ]
  })

  worker_sqs_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowGetQueueUrls"
        Effect = "Allow"
        Action = ["sqs:GetQueueUrl"]
        Resource = [
          aws_sqs_queue.analysis_requests.arn,
          aws_sqs_queue.analysis_results.arn,
        ]
      },
      {
        Sid    = "AllowRequestsConsume"
        Effect = "Allow"
        Action = [
          "sqs:ReceiveMessage",
          "sqs:DeleteMessage",
          "sqs:ChangeMessageVisibility",
        ]
        Resource = aws_sqs_queue.analysis_requests.arn
      },
      {
        Sid      = "AllowResultsSend"
        Effect   = "Allow"
        Action   = ["sqs:SendMessage"]
        Resource = aws_sqs_queue.analysis_results.arn
      }
    ]
  })

  # --- Step 6 ADOT sidecar telemetry policy (attached strictly to core-api & analytics-worker task roles) ---
  # CloudWatch OTLP (/v1/metrics) uses SigV4 service "monitoring" with cloudwatch:PutMetricData and
  # has no classic namespace condition; X-Ray OTLP (/v1/traces) uses PutTraceSegments/PutTelemetryRecords.
  telemetry_otlp_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "AllowCloudWatchOtlpMetrics"
        Effect   = "Allow"
        Action   = ["cloudwatch:PutMetricData"]
        Resource = "*"
      },
      {
        Sid    = "AllowXRayOtlpTraces"
        Effect = "Allow"
        Action = [
          "xray:PutTraceSegments",
          "xray:PutTelemetryRecords",
        ]
        Resource = "*"
      }
    ]
  })

  # --- Per-service ECS execution role secret scoping ---
  minimal_task_services = toset(["web", "keycloak", "db-init", "demo-runner"])

  execution_services = toset([
    "core-api",
    "analytics-worker",
    "web",
    "keycloak",
    "db-init",
    "demo-runner",
  ])

  service_secret_arns = {
    core-api = [
      aws_secretsmanager_secret.app["db_owner"].arn,
      aws_secretsmanager_secret.app["db_app"].arn,
      aws_secretsmanager_secret.app["ses_smtp"].arn,
    ]
    keycloak = [
      aws_secretsmanager_secret.app["db_keycloak"].arn,
      aws_secretsmanager_secret.app["keycloak_admin"].arn,
      aws_secretsmanager_secret.app["keycloak_clients"].arn,
    ]
    db-init = concat(
      [for s in aws_db_instance.main.master_user_secret : s.secret_arn],
      [
        aws_secretsmanager_secret.app["db_owner"].arn,
        aws_secretsmanager_secret.app["db_app"].arn,
        aws_secretsmanager_secret.app["db_keycloak"].arn,
      ]
    )
    demo-runner = [
      aws_secretsmanager_secret.app["keycloak_clients"].arn,
    ]
  }
}

# --- Task Roles ---

resource "aws_iam_role" "core_api_task" {
  name               = "${var.name_prefix}-core-api-task"
  description        = "Least-privilege ECS task role for core-api (S3 scoped prefixes, SQS, KMS)"
  assume_role_policy = local.testable_task_trust
}

resource "aws_iam_role_policy" "core_api_s3" {
  name   = "s3-scoped-access"
  role   = aws_iam_role.core_api_task.id
  policy = local.core_api_s3_policy
}

resource "aws_iam_role_policy" "core_api_kms" {
  name   = "kms-app-key"
  role   = aws_iam_role.core_api_task.id
  policy = local.core_api_kms_policy
}

resource "aws_iam_role_policy" "core_api_sqs" {
  name   = "sqs-scoped-access"
  role   = aws_iam_role.core_api_task.id
  policy = local.core_api_sqs_policy
}

resource "aws_iam_role_policy" "core_api_telemetry" {
  name   = "telemetry-cloudwatch-otlp"
  role   = aws_iam_role.core_api_task.id
  policy = local.telemetry_otlp_policy
}

resource "aws_iam_role" "analytics_worker_task" {
  name               = "${var.name_prefix}-analytics-worker-task"
  description        = "Least-privilege ECS task role for analytics-worker (S3 jobs/* + ListBucket, SQS, KMS, OTLP telemetry)"
  assume_role_policy = local.testable_task_trust
}

resource "aws_iam_role_policy" "analytics_worker_s3" {
  name   = "s3-scoped-access"
  role   = aws_iam_role.analytics_worker_task.id
  policy = local.worker_s3_policy
}

resource "aws_iam_role_policy" "analytics_worker_kms" {
  name   = "kms-app-key"
  role   = aws_iam_role.analytics_worker_task.id
  policy = local.worker_kms_policy
}

resource "aws_iam_role_policy" "analytics_worker_sqs" {
  name   = "sqs-scoped-access"
  role   = aws_iam_role.analytics_worker_task.id
  policy = local.worker_sqs_policy
}

resource "aws_iam_role_policy" "analytics_worker_telemetry" {
  name   = "telemetry-cloudwatch-otlp"
  role   = aws_iam_role.analytics_worker_task.id
  policy = local.telemetry_otlp_policy
}

resource "aws_iam_role" "minimal_task" {
  for_each = local.minimal_task_services

  name               = "${var.name_prefix}-${each.key}-task"
  description        = "Minimal ECS task role for ${each.key} (zero extra AWS API permissions)"
  assume_role_policy = local.ecs_tasks_only_trust
}

# --- Per-Service ECS Task Execution Roles ---

resource "aws_iam_role" "execution" {
  for_each = local.execution_services

  name               = "${var.name_prefix}-${each.key}-exec"
  description        = "Scoped ECS task execution role for ${each.key}"
  assume_role_policy = local.ecs_tasks_only_trust
}

resource "aws_iam_role_policy_attachment" "execution_base" {
  for_each = aws_iam_role.execution

  role       = each.value.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

resource "aws_iam_role_policy" "execution_secrets" {
  for_each = local.service_secret_arns

  name = "secrets-scoped-read"
  role = aws_iam_role.execution[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "AllowReadServiceSecretsOnly"
        Effect   = "Allow"
        Action   = ["secretsmanager:GetSecretValue"]
        Resource = each.value
      },
      {
        Sid      = "AllowDecryptSecretsKmsKey"
        Effect   = "Allow"
        Action   = ["kms:Decrypt", "kms:DescribeKey"]
        Resource = var.kms_key_arn
      }
    ]
  })
}
