output "vpc_id" {
  description = "ID of the disposable demo VPC."
  value       = aws_vpc.main.id
}

output "vpc_cidr" {
  description = "IPv4 CIDR block of the disposable demo VPC."
  value       = aws_vpc.main.cidr_block
}

output "vpc_dns_resolver_ip" {
  description = "AmazonProvidedDNS resolver IP (VPC base + 2), usable as nginx NGINX_RESOLVER fallback if 169.254.169.253 is unreachable."
  value       = local.vpc_dns_resolver_ip
}

output "public_subnet_ids" {
  description = "Ordered list of the two public subnet IDs (ALB and Fargate tasks with zero public ingress)."
  value       = local.ordered_public_subnet_ids
}

output "private_subnet_ids" {
  description = "Ordered list of the two private subnet IDs (RDS PostgreSQL 17 DB Subnet Group)."
  value       = [for idx in sort(keys(aws_subnet.private)) : aws_subnet.private[idx].id]
}

output "public_route_table_id" {
  description = "ID of the public route table."
  value       = aws_route_table.public.id
}

output "private_route_table_id" {
  description = "ID of the private route table (no internet route; S3 Gateway Endpoint attached)."
  value       = aws_route_table.private.id
}

output "s3_gateway_endpoint_id" {
  description = "ID of the free S3 Gateway VPC Endpoint attached to both public and private route tables."
  value       = aws_vpc_endpoint.s3.id
}

output "cloudmap_namespace_id" {
  description = "ID of the AWS Cloud Map private DNS namespace."
  value       = aws_service_discovery_private_dns_namespace.internal.id
}

output "cloudmap_namespace_name" {
  description = "Domain name of the AWS Cloud Map private DNS namespace."
  value       = aws_service_discovery_private_dns_namespace.internal.name
}

output "cloudmap_service_arns" {
  description = "Map of internal service name (core-api, keycloak) to Cloud Map service ARN."
  value       = { for name, svc in aws_service_discovery_service.internal : name => svc.arn }
}

output "core_api_internal_url" {
  description = "FQDN URL for nginx CORE_API_URL resolved via Cloud Map private DNS."
  value       = "http://core-api.${var.cloudmap_namespace}:8080"
}

output "keycloak_internal_url" {
  description = "FQDN URL for core-api internal JWKS resolution via Cloud Map private DNS."
  value       = "http://keycloak.${var.cloudmap_namespace}:8080"
}

output "security_group_ids" {
  description = "Map of tier name to Security Group ID (alb, web, core-api, keycloak, rds, analytics-worker, db-init, demo-runner)."
  value       = { for tier, sg in aws_security_group.tier : tier => sg.id }
}

output "alb_arn" {
  description = "ARN of the public Application Load Balancer."
  value       = aws_lb.main.arn
}

output "alb_dns_name" {
  description = "AWS DNS name of the public Application Load Balancer."
  value       = aws_lb.main.dns_name
}

output "alb_https_enabled" {
  description = "Whether the ALB :443 HTTPS listener and Route 53 alias records were provisioned."
  value       = local.https_enabled
}

output "target_group_arns" {
  description = "Map of ALB target group ARNs (web, keycloak)."
  value = {
    web      = aws_lb_target_group.web.arn
    keycloak = aws_lb_target_group.keycloak.arn
  }
}
