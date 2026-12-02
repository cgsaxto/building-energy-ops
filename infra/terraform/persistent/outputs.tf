output "aws_region" {
  description = "AWS region of the persistent stack."
  value       = var.aws_region
}

output "state_bucket_name" {
  description = "Name of the S3 bucket storing Terraform remote state and native lockfiles."
  value       = aws_s3_bucket.tfstate.bucket
}

output "state_bucket_arn" {
  description = "ARN of the Terraform remote-state S3 bucket."
  value       = aws_s3_bucket.tfstate.arn
}

output "kms_key_id" {
  description = "ID of the shared customer-managed KMS key."
  value       = aws_kms_key.main.key_id
}

output "kms_key_arn" {
  description = "ARN of the shared customer-managed KMS key."
  value       = aws_kms_key.main.arn
}

output "kms_key_alias" {
  description = "Alias of the shared customer-managed KMS key."
  value       = aws_kms_alias.main.name
}

output "ecr_repository_urls" {
  description = "Map of service name to ECR repository URL."
  value       = { for name, repo in aws_ecr_repository.service : name => repo.repository_url }
}

output "ecr_repository_arns" {
  description = "Map of service name to ECR repository ARN."
  value       = { for name, repo in aws_ecr_repository.service : name => repo.arn }
}

output "domain_name" {
  description = "Configured public domain name (null when public DNS/TLS is disabled)."
  value       = var.domain_name
}

output "auth_domain_name" {
  description = "Configured Keycloak hostname SAN (null when omitted)."
  value       = var.auth_domain_name
}

output "hosted_zone_id" {
  description = "Route 53 public hosted zone ID (null when domain_name is null)."
  value       = local.effective_hosted_zone_id
}

output "hosted_zone_name_servers" {
  description = "Authoritative name servers when Terraform created the Route 53 hosted zone (empty otherwise)."
  value       = local.create_hosted_zone ? aws_route53_zone.public[0].name_servers : []
}

output "acm_certificate_arn" {
  description = "Validated ACM certificate ARN for the ALB in eu-west-1 (null when domain_name is null)."
  value       = local.manage_public_dns ? aws_acm_certificate_validation.main[0].certificate_arn : null
}

output "ses_domain_identity_arn" {
  description = "SES domain identity ARN (null when domain_name is null)."
  value       = local.manage_public_dns ? aws_ses_domain_identity.main[0].arn : null
}

output "ses_verified_emails" {
  description = "Verified SES sandbox email identities."
  value       = sort(keys(aws_ses_email_identity.recipient))
}

output "github_oidc_provider_arn" {
  description = "ARN of the GitHub Actions OIDC identity provider."
  value       = aws_iam_openid_connect_provider.github.arn
}

output "github_plan_role_arn" {
  description = "ARN of the read-only IAM role assumed by GitHub Actions for terraform plan."
  value       = aws_iam_role.github_plan.arn
}

output "monthly_budget_name" {
  description = "Name of the monthly AWS Budgets alert (null when budget_alert_emails is empty)."
  value       = length(aws_budgets_budget.monthly) > 0 ? aws_budgets_budget.monthly[0].name : null
}

output "xray_transaction_search_enabled" {
  description = "Whether account-level CloudWatch/X-Ray Transaction Search is enabled in eu-west-1."
  value       = var.enable_xray_transaction_search
}

output "xray_indexing_percentage" {
  description = "Configured Transaction Search indexing percentage (null when Transaction Search is disabled)."
  value       = var.enable_xray_transaction_search ? var.xray_indexing_percentage : null
}
