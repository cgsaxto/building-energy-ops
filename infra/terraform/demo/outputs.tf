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
