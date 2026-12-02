mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
      arn        = "arn:aws:sts::123456789012:assumed-role/AWSReservedSSO_Admin/local-test"
      user_id    = "AROAEXAMPLE:local-test"
    }
  }

  mock_resource "aws_s3_bucket" {
    defaults = {
      id  = "energyops-demo-data-123456789012-eu-west-1"
      arn = "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1"
    }
  }

  mock_resource "aws_db_instance" {
    defaults = {
      address  = "energyops-demo-postgres.abcdefghijkl.eu-west-1.rds.amazonaws.com"
      endpoint = "energyops-demo-postgres.abcdefghijkl.eu-west-1.rds.amazonaws.com:5432"
      port     = 5432
      master_user_secret = [
        {
          kms_key_id    = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
          secret_arn    = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
          secret_status = "active"
        }
      ]
    }
  }
}

variables {
  name_prefix           = "energyops-demo"
  kms_key_arn           = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
  private_subnet_ids    = ["subnet-priv-1", "subnet-priv-2"]
  rds_security_group_id = "sg-rds-mock"
}

run "data_module_enforces_s3_sqs_rds_secrets_iam_and_destroys_cleanly" {
  command = apply

  module {
    source = "./modules/data"
  }

  override_resource {
    target = aws_sqs_queue.analysis_requests
    values = {
      arn = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests"
      url = "https://sqs.eu-west-1.amazonaws.com/123456789012/analysis-requests"
    }
  }

  override_resource {
    target = aws_sqs_queue.analysis_requests_dlq
    values = {
      arn = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests-dlq"
      url = "https://sqs.eu-west-1.amazonaws.com/123456789012/analysis-requests-dlq"
    }
  }

  override_resource {
    target = aws_sqs_queue.analysis_results
    values = {
      arn = "arn:aws:sqs:eu-west-1:123456789012:analysis-results"
      url = "https://sqs.eu-west-1.amazonaws.com/123456789012/analysis-results"
    }
  }

  override_resource {
    target = aws_sqs_queue.analysis_results_dlq
    values = {
      arn = "arn:aws:sqs:eu-west-1:123456789012:analysis-results-dlq"
      url = "https://sqs.eu-west-1.amazonaws.com/123456789012/analysis-results-dlq"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["db_owner"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-owner-AAAAAA"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["db_app"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-app-BBBBBB"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["db_keycloak"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/keycloak-CCCCCC"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["keycloak_admin"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/bootstrap-admin-DDDDDD"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["keycloak_clients"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/client-secrets-EEEEEE"
    }
  }

  override_resource {
    target = aws_secretsmanager_secret.app["ses_smtp"]
    values = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/ses/smtp-credentials-FFFFFF"
    }
  }

  # 1. S3 bucket hardening: Block Public Access, versioning, SSE-KMS + Bucket Key, TLS-only policy, disposable force_destroy
  assert {
    condition = (
      aws_s3_bucket.app.bucket == "energyops-demo-data-123456789012-eu-west-1" &&
      aws_s3_bucket.app.force_destroy == true &&
      aws_s3_bucket_versioning.app.versioning_configuration[0].status == "Enabled" &&
      aws_s3_bucket_public_access_block.app.block_public_acls == true &&
      aws_s3_bucket_public_access_block.app.block_public_policy == true &&
      aws_s3_bucket_public_access_block.app.ignore_public_acls == true &&
      aws_s3_bucket_public_access_block.app.restrict_public_buckets == true &&
      one(aws_s3_bucket_server_side_encryption_configuration.app.rule).bucket_key_enabled == true &&
      one(aws_s3_bucket_server_side_encryption_configuration.app.rule).apply_server_side_encryption_by_default[0].sse_algorithm == "aws:kms" &&
      one(aws_s3_bucket_server_side_encryption_configuration.app.rule).apply_server_side_encryption_by_default[0].kms_master_key_id == var.kms_key_arn &&
      strcontains(aws_s3_bucket_policy.app.policy, "DenyInsecureTransport") &&
      strcontains(aws_s3_bucket_policy.app.policy, "aws:SecureTransport")
    )
    error_message = "App S3 bucket must enable versioning, Block Public Access, SSE-KMS with Bucket Key, force_destroy, and TLS-only bucket policy."
  }

  # 2. SQS queues: exact names, <queue>-dlq, SSE-SQS, 900s / 60s visibility, maxReceiveCount = 5, TLS-only queue policies
  assert {
    condition = (
      aws_sqs_queue.analysis_requests.name == "analysis-requests" &&
      aws_sqs_queue.analysis_requests_dlq.name == "analysis-requests-dlq" &&
      aws_sqs_queue.analysis_requests.visibility_timeout_seconds == 900 &&
      aws_sqs_queue.analysis_requests.sqs_managed_sse_enabled == true &&
      aws_sqs_queue.analysis_requests_dlq.sqs_managed_sse_enabled == true &&
      jsondecode(aws_sqs_queue.analysis_requests.redrive_policy).maxReceiveCount == 5 &&
      jsondecode(aws_sqs_queue.analysis_requests.redrive_policy).deadLetterTargetArn == "arn:aws:sqs:eu-west-1:123456789012:analysis-requests-dlq" &&
      aws_sqs_queue.analysis_results.name == "analysis-results" &&
      aws_sqs_queue.analysis_results_dlq.name == "analysis-results-dlq" &&
      aws_sqs_queue.analysis_results.visibility_timeout_seconds == 60 &&
      aws_sqs_queue.analysis_results.sqs_managed_sse_enabled == true &&
      aws_sqs_queue.analysis_results_dlq.sqs_managed_sse_enabled == true &&
      jsondecode(aws_sqs_queue.analysis_results.redrive_policy).maxReceiveCount == 5 &&
      jsondecode(aws_sqs_queue.analysis_results.redrive_policy).deadLetterTargetArn == "arn:aws:sqs:eu-west-1:123456789012:analysis-results-dlq" &&
      length(aws_sqs_queue_policy.deny_insecure_transport) == 4 &&
      alltrue([for p in aws_sqs_queue_policy.deny_insecure_transport : strcontains(p.policy, "aws:SecureTransport")])
    )
    error_message = "SQS queues must use exact names (<queue>-dlq), SSE-SQS, 900s/60s visibility, maxReceiveCount=5, and TLS-only policies."
  }

  # 3. RDS PostgreSQL 17: private, KMS encrypted, rds.force_ssl = 1, RDS-managed master password (never in state)
  assert {
    condition = (
      aws_db_instance.main.engine == "postgres" &&
      startswith(aws_db_instance.main.engine_version, "17") &&
      aws_db_instance.main.instance_class == "db.t4g.micro" &&
      aws_db_instance.main.publicly_accessible == false &&
      aws_db_instance.main.storage_encrypted == true &&
      aws_db_instance.main.kms_key_id == var.kms_key_arn &&
      aws_db_instance.main.manage_master_user_password == true &&
      aws_db_instance.main.master_user_secret_kms_key_id == var.kms_key_arn &&
      aws_db_instance.main.ca_cert_identifier == "rds-ca-rsa2048-g1" &&
      aws_db_instance.main.backup_retention_period == 7 &&
      aws_db_instance.main.deletion_protection == false &&
      aws_db_instance.main.skip_final_snapshot == true &&
      anytrue([for p in aws_db_parameter_group.postgres17.parameter : p.name == "rds.force_ssl" && p.value == "1"])
    )
    error_message = "RDS must be private PG17 db.t4g.micro with KMS encryption, rds.force_ssl=1, CA cert pinned, and RDS-managed master password."
  }

  # 4. Secrets Manager Option A: 6 KMS-encrypted empty containers, recovery_window_in_days = 0
  assert {
    condition = (
      length(aws_secretsmanager_secret.app) == 6 &&
      alltrue([for s in aws_secretsmanager_secret.app : s.kms_key_id == var.kms_key_arn && s.recovery_window_in_days == 0])
    )
    error_message = "All 6 Secrets Manager containers must be KMS-encrypted with recovery_window_in_days = 0 and no secret values in state."
  }

  # 5. core-api S3 IAM policy: scoped prefixes, DeleteObject ONLY on meter-drop/*, explicit Deny Delete on reports/raw-archive/jobs
  assert {
    condition = (
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_s3.policy).Statement : st
        if st.Sid == "AllowListAppBucket" && st.Effect == "Allow" && contains(st.Action, "s3:ListBucket") && st.Resource == "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_s3.policy).Statement : st
        if st.Sid == "AllowReportsReadWrite" && st.Effect == "Allow" && toset(st.Action) == toset(["s3:GetObject", "s3:PutObject"]) && st.Resource == "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/reports/*"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_s3.policy).Statement : st
        if st.Sid == "AllowMeterDropReadWriteDelete" && st.Effect == "Allow" && toset(st.Action) == toset(["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]) && st.Resource == "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/meter-drop/*"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_s3.policy).Statement : st
        if st.Sid == "AllowRawArchiveAndJobsReadWrite" && st.Effect == "Allow" && toset(st.Action) == toset(["s3:GetObject", "s3:PutObject"]) && toset(st.Resource) == toset(["arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/raw-archive/*", "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/jobs/*"])
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_s3.policy).Statement : st
        if st.Sid == "DenyImmutablePrefixDeletion" && st.Effect == "Deny" && contains(st.Action, "s3:DeleteObject") && contains(st.Action, "s3:DeleteObjectVersion") && contains(st.Resource, "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/reports/*")
      ]) == 1
    )
    error_message = "core-api S3 policy must grant exact prefix permissions and explicitly deny deleting reports/*, raw-archive/*, and jobs/*."
  }

  # 6. analytics-worker S3 IAM policy: jobs/* Get/Put + bucket s3:ListBucket with NO Condition (no s3:prefix!)
  assert {
    condition = (
      length(jsondecode(aws_iam_role_policy.analytics_worker_s3.policy).Statement) == 2 &&
      length([
        for st in jsondecode(aws_iam_role_policy.analytics_worker_s3.policy).Statement : st
        if st.Effect == "Allow" && toset(st.Action) == toset(["s3:ListBucket"]) && st.Resource == "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1" && !contains(keys(st), "Condition")
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.analytics_worker_s3.policy).Statement : st
        if st.Effect == "Allow" && toset(st.Action) == toset(["s3:GetObject", "s3:PutObject"]) && st.Resource == "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1/jobs/*"
      ]) == 1 &&
      !strcontains(aws_iam_role_policy.analytics_worker_s3.policy, "reports/") &&
      !strcontains(aws_iam_role_policy.analytics_worker_s3.policy, "meter-drop/") &&
      !strcontains(aws_iam_role_policy.analytics_worker_s3.policy, "DeleteObject") &&
      !strcontains(aws_iam_role_policy.analytics_worker_s3.policy, "s3:prefix")
    )
    error_message = "analytics-worker S3 policy must grant jobs/* Get/Put and bucket ListBucket WITHOUT any s3:prefix condition."
  }

  # 7. KMS policies for both roles: GenerateDataKey + Decrypt scoped to shared KMS key ARN
  assert {
    condition = (
      contains(jsondecode(aws_iam_role_policy.core_api_kms.policy).Statement[0].Action, "kms:GenerateDataKey") &&
      contains(jsondecode(aws_iam_role_policy.core_api_kms.policy).Statement[0].Action, "kms:Decrypt") &&
      jsondecode(aws_iam_role_policy.core_api_kms.policy).Statement[0].Resource == var.kms_key_arn &&
      contains(jsondecode(aws_iam_role_policy.analytics_worker_kms.policy).Statement[0].Action, "kms:GenerateDataKey") &&
      contains(jsondecode(aws_iam_role_policy.analytics_worker_kms.policy).Statement[0].Action, "kms:Decrypt") &&
      jsondecode(aws_iam_role_policy.analytics_worker_kms.policy).Statement[0].Resource == var.kms_key_arn
    )
    error_message = "Both core-api and analytics-worker must have kms:GenerateDataKey and kms:Decrypt scoped to the shared KMS key."
  }

  # 8. SQS policies for both roles: GetQueueUrl, PR #6 GetQueueAttributes on analysis-requests, DLQ metrics, least-privilege send/consume
  assert {
    condition = (
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_sqs.policy).Statement : st
        if st.Sid == "AllowGetQueueUrls" && toset(st.Action) == toset(["sqs:GetQueueUrl"]) && length(st.Resource) == 4
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_sqs.policy).Statement : st
        if st.Sid == "AllowRequestsSendAndMetrics" && toset(st.Action) == toset(["sqs:SendMessage", "sqs:GetQueueAttributes"]) && st.Resource == "arn:aws:sqs:eu-west-1:123456789012:analysis-requests"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_sqs.policy).Statement : st
        if st.Sid == "AllowResultsConsume" && toset(st.Action) == toset(["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes"]) && st.Resource == "arn:aws:sqs:eu-west-1:123456789012:analysis-results"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.core_api_sqs.policy).Statement : st
        if st.Sid == "AllowDlqMetrics" && toset(st.Action) == toset(["sqs:GetQueueAttributes"]) && toset(st.Resource) == toset(["arn:aws:sqs:eu-west-1:123456789012:analysis-requests-dlq", "arn:aws:sqs:eu-west-1:123456789012:analysis-results-dlq"])
      ]) == 1 &&
      !strcontains(aws_iam_role_policy.core_api_sqs.policy, "CreateQueue") &&
      length([
        for st in jsondecode(aws_iam_role_policy.analytics_worker_sqs.policy).Statement : st
        if st.Sid == "AllowGetQueueUrls" && toset(st.Action) == toset(["sqs:GetQueueUrl"]) && toset(st.Resource) == toset(["arn:aws:sqs:eu-west-1:123456789012:analysis-requests", "arn:aws:sqs:eu-west-1:123456789012:analysis-results"])
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.analytics_worker_sqs.policy).Statement : st
        if st.Sid == "AllowRequestsConsume" && toset(st.Action) == toset(["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility"]) && st.Resource == "arn:aws:sqs:eu-west-1:123456789012:analysis-requests"
      ]) == 1 &&
      length([
        for st in jsondecode(aws_iam_role_policy.analytics_worker_sqs.policy).Statement : st
        if st.Sid == "AllowResultsSend" && toset(st.Action) == toset(["sqs:SendMessage"]) && st.Resource == "arn:aws:sqs:eu-west-1:123456789012:analysis-results"
      ]) == 1 &&
      !strcontains(aws_iam_role_policy.analytics_worker_sqs.policy, "-dlq")
    )
    error_message = "SQS IAM policies must enforce exact least-privilege queue actions for both core-api (incl. PR #6 requests GetQueueAttributes) and analytics-worker."
  }

  # 9. Per-service Secrets Manager execution-role isolation
  assert {
    condition = (
      toset(keys(aws_iam_role_policy.execution_secrets)) == toset(["core-api", "keycloak", "db-init", "demo-runner"]) &&
      !strcontains(aws_iam_role_policy.execution_secrets["core-api"].policy, "rds!db-") &&
      !strcontains(aws_iam_role_policy.execution_secrets["core-api"].policy, "keycloak") &&
      !strcontains(aws_iam_role_policy.execution_secrets["keycloak"].policy, "energyops-owner") &&
      !strcontains(aws_iam_role_policy.execution_secrets["keycloak"].policy, "rds!db-") &&
      strcontains(aws_iam_role_policy.execution_secrets["db-init"].policy, "rds!db-") &&
      !strcontains(aws_iam_role_policy.execution_secrets["db-init"].policy, "ses/smtp") &&
      !strcontains(aws_iam_role_policy.execution_secrets["demo-runner"].policy, "db/")
    )
    error_message = "ECS execution roles must isolate Secrets Manager read access strictly per service (only db-init reads RDS master secret; analytics-worker and web read none)."
  }

  # 10. Step 6 ADOT sidecar telemetry permissions strictly on core-api & analytics-worker task roles
  assert {
    condition = (
      alltrue([
        for pol in [aws_iam_role_policy.core_api_telemetry.policy, aws_iam_role_policy.analytics_worker_telemetry.policy] : (
          length([
            for st in jsondecode(pol).Statement : st
            if st.Sid == "AllowCloudWatchOtlpMetrics" && toset(st.Action) == toset(["cloudwatch:PutMetricData"]) && st.Resource == "*" && !contains(keys(st), "Condition")
          ]) == 1 &&
          length([
            for st in jsondecode(pol).Statement : st
            if st.Sid == "AllowXRayOtlpTraces" && toset(st.Action) == toset(["xray:PutTraceSegments", "xray:PutTelemetryRecords"]) && st.Resource == "*"
          ]) == 1 &&
          !strcontains(pol, "DeleteAlarms") &&
          !strcontains(pol, "logs:")
        )
      ])
    )
    error_message = "Both core-api and analytics-worker task roles must allow only cloudwatch:PutMetricData (unconditioned for OTLP) and xray:PutTraceSegments/PutTelemetryRecords."
  }
}

run "data_module_allows_explicit_operator_role_assumption_when_configured" {
  command = plan

  module {
    source = "./modules/data"
  }

  variables {
    allow_task_role_assumption_principal_arns = ["arn:aws:iam::123456789012:role/AWSReservedSSO_Admin"]
  }

  assert {
    condition = (
      strcontains(aws_iam_role.core_api_task.assume_role_policy, "arn:aws:iam::123456789012:role/AWSReservedSSO_Admin") &&
      strcontains(aws_iam_role.analytics_worker_task.assume_role_policy, "arn:aws:iam::123456789012:role/AWSReservedSSO_Admin") &&
      !strcontains(aws_iam_role.minimal_task["web"].assume_role_policy, "AWSReservedSSO_Admin")
    )
    error_message = "Optional operator role assumption must apply only to core-api and analytics-worker task roles when explicitly configured."
  }
}

run "data_module_rejects_wildcard_assumption_principal" {
  command = plan

  module {
    source = "./modules/data"
  }

  variables {
    allow_task_role_assumption_principal_arns = ["*"]
  }

  expect_failures = [var.allow_task_role_assumption_principal_arns]
}

run "data_module_rejects_non_pg17_engine_version" {
  command = plan

  module {
    source = "./modules/data"
  }

  variables {
    rds_engine_version = "16.4"
  }

  expect_failures = [var.rds_engine_version]
}

run "data_module_rejects_kms_key_outside_eu_west_1" {
  command = plan

  module {
    source = "./modules/data"
  }

  variables {
    kms_key_arn = "arn:aws:kms:us-east-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
  }

  expect_failures = [var.kms_key_arn]
}
