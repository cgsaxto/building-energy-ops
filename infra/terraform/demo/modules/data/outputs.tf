output "app_bucket_name" {
  description = "Name of the disposable application S3 bucket."
  value       = aws_s3_bucket.app.bucket
}

output "app_bucket_arn" {
  description = "ARN of the disposable application S3 bucket."
  value       = aws_s3_bucket.app.arn
}

output "sqs_queue_names" {
  description = "Map of queue key to SQS queue name (for CloudWatch Alarm dimensions)."
  value = {
    analysis_requests     = aws_sqs_queue.analysis_requests.name
    analysis_requests_dlq = aws_sqs_queue.analysis_requests_dlq.name
    analysis_results      = aws_sqs_queue.analysis_results.name
    analysis_results_dlq  = aws_sqs_queue.analysis_results_dlq.name
  }
}

output "sqs_queue_urls" {
  description = "Map of queue key to SQS queue URL."
  value = {
    analysis_requests     = aws_sqs_queue.analysis_requests.url
    analysis_requests_dlq = aws_sqs_queue.analysis_requests_dlq.url
    analysis_results      = aws_sqs_queue.analysis_results.url
    analysis_results_dlq  = aws_sqs_queue.analysis_results_dlq.url
  }
}

output "sqs_queue_arns" {
  description = "Map of queue key to SQS queue ARN."
  value = {
    analysis_requests     = aws_sqs_queue.analysis_requests.arn
    analysis_requests_dlq = aws_sqs_queue.analysis_requests_dlq.arn
    analysis_results      = aws_sqs_queue.analysis_results.arn
    analysis_results_dlq  = aws_sqs_queue.analysis_results_dlq.arn
  }
}

output "rds_endpoint" {
  description = "RDS PostgreSQL 17 host:port endpoint."
  value       = aws_db_instance.main.endpoint
}

output "rds_address" {
  description = "RDS PostgreSQL 17 hostname."
  value       = aws_db_instance.main.address
}

output "rds_port" {
  description = "RDS PostgreSQL 17 port."
  value       = aws_db_instance.main.port
}

output "rds_master_user_secret_arn" {
  description = "ARN of the RDS-managed master password secret in Secrets Manager (not stored in Terraform state)."
  value       = try(aws_db_instance.main.master_user_secret[0].secret_arn, null)
}

output "app_secret_arns" {
  description = "Map of secret key to Secrets Manager ARN (empty containers populated out-of-band; zero values in state)."
  value       = { for k, s in aws_secretsmanager_secret.app : k => s.arn }
}

output "task_role_arns" {
  description = "Map of ECS service name to least-privilege task role ARN."
  value = merge(
    {
      core-api         = aws_iam_role.core_api_task.arn
      analytics-worker = aws_iam_role.analytics_worker_task.arn
    },
    { for k, r in aws_iam_role.minimal_task : k => r.arn }
  )
}

output "execution_role_arns" {
  description = "Map of ECS service name to scoped task execution role ARN."
  value       = { for k, r in aws_iam_role.execution : k => r.arn }
}

output "core_api_iam_policies" {
  description = "Rendered non-sensitive IAM policy JSON documents for the core-api task role (for automated verification)."
  value = {
    s3        = local.core_api_s3_policy
    kms       = local.core_api_kms_policy
    sqs       = local.core_api_sqs_policy
    telemetry = local.telemetry_otlp_policy
  }
}

output "analytics_worker_iam_policies" {
  description = "Rendered non-sensitive IAM policy JSON documents for the analytics-worker task role (for automated verification)."
  value = {
    s3        = local.worker_s3_policy
    kms       = local.worker_kms_policy
    sqs       = local.worker_sqs_policy
    telemetry = local.telemetry_otlp_policy
  }
}
