# Least-privilege Security Groups per ADR-0026 and ADR-0025:
# - Explicit aws_vpc_security_group_ingress_rule / egress_rule resources (zero inline rules,
#   zero blanket 0.0.0.0/0 all-ports egress).
# - Observability ports 8081 (core-api Actuator), 9100 (analytics-worker Prometheus), and
#   4318 (ADOT OTLP sidecar) have ZERO external or cross-task ingress rules.
# - analytics-worker, db-init, and demo-runner have ZERO ingress rules.
# - rds has ZERO egress rules.

locals {
  security_group_descriptions = {
    alb              = "Public Application Load Balancer (HTTPS 443 and HTTP 80 redirect/503 only)"
    web              = "Staff console nginx Fargate tasks (port 80 from ALB only)"
    core-api         = "core-api Fargate tasks (port 8080 from web and demo-runner only; 8081 loopback only)"
    keycloak         = "Keycloak Fargate tasks (8080 from ALB/core-api/demo-runner; 9000 health from ALB only)"
    rds              = "Private RDS PostgreSQL 17 (port 5432 from core-api, keycloak, and db-init only)"
    analytics-worker = "analytics-worker Fargate tasks (SQS-driven, zero inbound rules; 9100 loopback only)"
    db-init          = "One-off RDS role and database initialization task (zero inbound rules)"
    demo-runner      = "Ephemeral demo replay task (zero inbound rules)"
  }

  # Exact allowed internal SG-to-SG flows (ADR-0026). Every flow creates a mirrored
  # ingress rule on `to` and egress rule on `from`.
  internal_flows = {
    alb_to_web_http = {
      from        = "alb"
      to          = "web"
      port        = 80
      description = "ALB forwards console and /api traffic to web nginx:80"
    }
    alb_to_keycloak_http = {
      from        = "alb"
      to          = "keycloak"
      port        = 8080
      description = "ALB forwards OIDC auth traffic to Keycloak:8080"
    }
    alb_to_keycloak_health = {
      from        = "alb"
      to          = "keycloak"
      port        = 9000
      description = "ALB performs Keycloak 26 management health checks on port 9000"
    }
    web_to_core_api = {
      from        = "web"
      to          = "core-api"
      port        = 8080
      description = "web nginx proxies /api/ to core-api:8080 via Cloud Map DNS"
    }
    core_api_to_keycloak = {
      from        = "core-api"
      to          = "keycloak"
      port        = 8080
      description = "core-api fetches OIDC JWKS from Keycloak:8080 over internal DNS"
    }
    core_api_to_rds = {
      from        = "core-api"
      to          = "rds"
      port        = 5432
      description = "core-api connects to RDS PostgreSQL:5432"
    }
    keycloak_to_rds = {
      from        = "keycloak"
      to          = "rds"
      port        = 5432
      description = "Keycloak connects to RDS PostgreSQL:5432"
    }
    db_init_to_rds = {
      from        = "db-init"
      to          = "rds"
      port        = 5432
      description = "RDS role/database initialization task connects to PostgreSQL:5432"
    }
    demo_runner_to_core_api = {
      from        = "demo-runner"
      to          = "core-api"
      port        = 8080
      description = "Ephemeral demo-runner task calls core-api:8080"
    }
    demo_runner_to_keycloak = {
      from        = "demo-runner"
      to          = "keycloak"
      port        = 8080
      description = "Ephemeral demo-runner task obtains OIDC tokens from Keycloak:8080"
    }
  }

  # Fargate task tiers needing DNS (VPC +2 and 169.254.169.253) and outbound HTTPS (443)
  # for ECR pulls, S3 Gateway Endpoint, SQS, Secrets Manager, CloudWatch Logs/OTLP, and weather APIs.
  fargate_task_tiers = toset([
    "web",
    "core-api",
    "keycloak",
    "analytics-worker",
    "db-init",
    "demo-runner",
  ])

  dns_targets = {
    vpc_plus_two   = "${local.vpc_dns_resolver_ip}/32"
    aws_link_local = "169.254.169.253/32"
  }

  dns_egress_matrix = merge([
    for tier in local.fargate_task_tiers : merge([
      for dns_name, dns_cidr in local.dns_targets : {
        "${tier}_${dns_name}_udp" = {
          tier     = tier
          cidr     = dns_cidr
          protocol = "udp"
          target   = dns_name
        }
        "${tier}_${dns_name}_tcp" = {
          tier     = tier
          cidr     = dns_cidr
          protocol = "tcp"
          target   = dns_name
        }
      }
    ]...)
  ]...)
}

resource "aws_security_group" "tier" {
  for_each = local.security_group_descriptions

  name        = "${var.name_prefix}-${each.key}-sg"
  description = each.value
  vpc_id      = aws_vpc.main.id

  tags = {
    Name = "${var.name_prefix}-${each.key}-sg"
    Tier = each.key
  }
}

# --- External ingress (ALB ONLY) ---

resource "aws_vpc_security_group_ingress_rule" "alb_https" {
  for_each = toset(var.alb_ingress_cidrs)

  security_group_id = aws_security_group.tier["alb"].id
  description       = "External HTTPS ingress to ALB (${each.value})"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = each.value
}

resource "aws_vpc_security_group_ingress_rule" "alb_http" {
  for_each = toset(var.alb_ingress_cidrs)

  security_group_id = aws_security_group.tier["alb"].id
  description       = "External HTTP ingress to ALB for 301 redirect or 503 fixed response (${each.value})"
  ip_protocol       = "tcp"
  from_port         = 80
  to_port           = 80
  cidr_ipv4         = each.value
}

# --- Internal SG-to-SG ingress & mirrored egress ---

resource "aws_vpc_security_group_ingress_rule" "internal" {
  for_each = local.internal_flows

  security_group_id            = aws_security_group.tier[each.value.to].id
  referenced_security_group_id = aws_security_group.tier[each.value.from].id
  description                  = each.value.description
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_egress_rule" "internal" {
  for_each = local.internal_flows

  security_group_id            = aws_security_group.tier[each.value.from].id
  referenced_security_group_id = aws_security_group.tier[each.value.to].id
  description                  = each.value.description
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

# --- Scoped VPC DNS egress (port 53 to VPC+2 and 169.254.169.253 only) for Fargate tasks ---

resource "aws_vpc_security_group_egress_rule" "fargate_dns" {
  for_each = local.dns_egress_matrix

  security_group_id = aws_security_group.tier[each.value.tier].id
  description       = "VPC DNS (${each.value.target}, ${upper(each.value.protocol)} 53)"
  ip_protocol       = each.value.protocol
  from_port         = 53
  to_port           = 53
  cidr_ipv4         = each.value.cidr
}

# --- Outbound HTTPS (443) for Fargate tasks (AWS APIs, S3 Gateway Endpoint, Met Éireann, Open-Meteo) ---

resource "aws_vpc_security_group_egress_rule" "fargate_https" {
  for_each = local.fargate_task_tiers

  security_group_id = aws_security_group.tier[each.key].id
  description       = "Outbound HTTPS (443) for ECR, S3 Gateway Endpoint, SQS, Secrets Manager, CloudWatch/OTLP, and weather feeds"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

# --- Outbound SES STARTTLS SMTP (587) strictly for core-api ---

resource "aws_vpc_security_group_egress_rule" "core_api_ses_smtp" {
  security_group_id = aws_security_group.tier["core-api"].id
  description       = "Outbound STARTTLS SMTP (587) for core-api notifications via Amazon SES"
  ip_protocol       = "tcp"
  from_port         = 587
  to_port           = 587
  cidr_ipv4         = "0.0.0.0/0"
}
