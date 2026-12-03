output "stack" {
  description = "Stack identifier for this disposable Terraform root."
  value       = "demo"
}

output "aws_region" {
  description = "AWS region of the disposable demo stack."
  value       = var.aws_region
}

output "resource_group_name" {
  description = "Name of the AWS Resource Group indexing disposable demo resources."
  value       = aws_resourcegroups_group.demo.name
}

output "resource_group_arn" {
  description = "ARN of the AWS Resource Group indexing disposable demo resources."
  value       = aws_resourcegroups_group.demo.arn
}

output "persistent_state_source" {
  description = "Read-only S3 URI of the persistent stack remote state consumed by this stack."
  value       = "s3://${var.persistent_state_bucket}/${var.persistent_state_key}"
}

output "public_dns_enabled" {
  description = "Whether public Route 53 records and ACM HTTPS listeners can be enabled from persistent outputs."
  value       = local.public_dns_enabled
}

output "shared_kms_key_arn" {
  description = "Read-only ARN of the shared KMS key owned by infra/terraform/persistent."
  value       = local.shared_kms_key_arn
}

output "shared_ecr_repository_urls" {
  description = "Read-only map of shared ECR repository URLs owned by infra/terraform/persistent."
  value       = local.shared_ecr_repository_urls
}

output "console_domain_name" {
  description = "Configured public console domain from persistent state (null when public DNS is disabled)."
  value       = local.console_domain_name
}

output "auth_domain_name" {
  description = "Configured public Keycloak domain from persistent state (null when omitted)."
  value       = local.auth_domain_name
}

output "hosted_zone_id" {
  description = "Route 53 hosted zone ID from persistent state (null when public DNS is disabled)."
  value       = local.hosted_zone_id
}

output "acm_certificate_arn" {
  description = "Validated ACM certificate ARN from persistent state (null when public DNS is disabled)."
  value       = local.acm_certificate_arn
}

output "ses_domain_identity_arn" {
  description = "SES domain identity ARN from persistent state (null when public DNS is disabled)."
  value       = local.ses_domain_identity_arn
}

output "vpc_id" {
  description = "ID of the disposable demo VPC."
  value       = module.network.vpc_id
}

output "vpc_dns_resolver_ip" {
  description = "AmazonProvidedDNS IP (VPC base + 2), usable as nginx NGINX_RESOLVER fallback if 169.254.169.253 is unreachable."
  value       = module.network.vpc_dns_resolver_ip
}

output "public_subnet_ids" {
  description = "Ordered list of public subnet IDs for ALB and zero-public-ingress Fargate tasks."
  value       = module.network.public_subnet_ids
}

output "private_subnet_ids" {
  description = "Ordered list of private subnet IDs for RDS PostgreSQL 17."
  value       = module.network.private_subnet_ids
}

output "s3_gateway_endpoint_id" {
  description = "ID of the free S3 Gateway VPC Endpoint."
  value       = module.network.s3_gateway_endpoint_id
}

output "cloudmap_namespace_id" {
  description = "ID of the Cloud Map private DNS namespace."
  value       = module.network.cloudmap_namespace_id
}

output "cloudmap_service_arns" {
  description = "Map of internal Cloud Map service ARNs (core-api, keycloak)."
  value       = module.network.cloudmap_service_arns
}

output "core_api_internal_url" {
  description = "Internal Cloud Map FQDN URL for nginx CORE_API_URL."
  value       = module.network.core_api_internal_url
}

output "keycloak_internal_url" {
  description = "Internal Cloud Map FQDN URL for core-api JWKS resolution."
  value       = module.network.keycloak_internal_url
}

output "security_group_ids" {
  description = "Map of tier Security Group IDs (alb, web, core-api, keycloak, rds, analytics-worker, db-init, demo-runner)."
  value       = module.network.security_group_ids
}

output "alb_dns_name" {
  description = "DNS name of the public Application Load Balancer."
  value       = module.network.alb_dns_name
}

output "alb_https_enabled" {
  description = "Whether the ALB :443 HTTPS listener and Route 53 alias records are enabled."
  value       = module.network.alb_https_enabled
}

output "target_group_arns" {
  description = "Map of ALB target group ARNs (web, keycloak)."
  value       = module.network.target_group_arns
}

output "app_bucket_name" {
  description = "Name of the disposable application S3 bucket (meter-drop, raw-archive, jobs, reports)."
  value       = module.data.app_bucket_name
}

output "app_bucket_arn" {
  description = "ARN of the disposable application S3 bucket."
  value       = module.data.app_bucket_arn
}

output "sqs_queue_names" {
  description = "Map of SQS queue names (analysis_requests, analysis_results, and both DLQs)."
  value       = module.data.sqs_queue_names
}

output "sqs_queue_urls" {
  description = "Map of SQS queue URLs (analysis_requests, analysis_results, and both DLQs)."
  value       = module.data.sqs_queue_urls
}

output "sqs_queue_arns" {
  description = "Map of SQS queue ARNs (analysis_requests, analysis_results, and both DLQs)."
  value       = module.data.sqs_queue_arns
}

output "rds_endpoint" {
  description = "RDS PostgreSQL 17 host:port endpoint."
  value       = module.data.rds_endpoint
}

output "rds_master_user_secret_arn" {
  description = "ARN of the RDS-managed master password secret in Secrets Manager."
  value       = module.data.rds_master_user_secret_arn
}

output "app_secret_arns" {
  description = "Map of Secrets Manager container ARNs populated out-of-band (zero values in Terraform state)."
  value       = module.data.app_secret_arns
}

output "task_role_arns" {
  description = "Map of least-privilege ECS task role ARNs."
  value       = module.data.task_role_arns
}

output "execution_role_arns" {
  description = "Map of per-service scoped ECS task execution role ARNs."
  value       = module.data.execution_role_arns
}

output "ecs_cluster_arn" {
  description = "ARN of the disposable demo ECS cluster."
  value       = module.services.ecs_cluster_arn
}

output "ecs_cluster_name" {
  description = "Name of the disposable demo ECS cluster."
  value       = module.services.ecs_cluster_name
}

output "ecs_service_names" {
  description = "Map of the four ECS service names (web, core-api, keycloak, analytics-worker)."
  value       = module.services.service_names
}

output "ecs_task_definition_arns" {
  description = "Map of all six ECS task definition ARNs (including one-off db-init and demo-runner)."
  value       = module.services.task_definition_arns
}

output "log_group_names" {
  description = "Map of workload name to KMS-encrypted CloudWatch Log Group name."
  value       = module.services.log_group_names
}

output "worker_scaling_alarm_names" {
  description = "Map of CloudWatch scaling alarm names for analytics-worker (scale_out, scale_in)."
  value       = module.services.worker_scaling_alarm_names
}

output "alerts_topic_arn" {
  description = "ARN of the KMS-encrypted SNS topic receiving operational CloudWatch alarm notifications."
  value       = module.observability.alerts_topic_arn
}

output "operational_alarm_names" {
  description = "Map of active operational CloudWatch alarm names (SQS oldest-message age + both DLQs; ImportLagHigh disabled by default)."
  value       = module.observability.operational_alarm_names
}

output "import_lag_alarm_enabled" {
  description = "Whether the ImportLagHigh CloudWatch alarm is enabled (false by default for the Oct 2026 demo dataset)."
  value       = module.observability.import_lag_alarm_enabled
}
