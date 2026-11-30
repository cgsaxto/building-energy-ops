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
