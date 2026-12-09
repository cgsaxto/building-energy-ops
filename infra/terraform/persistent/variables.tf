variable "aws_region" {
  description = "AWS EU region for all persistent resources (ADR-0011 + ADR-0027 allow eu-west-1 Ireland and eu-south-2 Spain/Aragon for EU data residency)."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = contains(["eu-west-1", "eu-south-2"], var.aws_region)
    error_message = "ADR-0011 and ADR-0027 restrict AWS deployments to EU allowlisted regions: eu-west-1 (Ireland) or eu-south-2 (Spain / Aragon)."
  }
}

variable "project_name" {
  description = "Short lowercase prefix used for naming shared resources."
  type        = string
  default     = "energyops"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,24}$", var.project_name))
    error_message = "project_name must be 2-25 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "state_bucket_name" {
  description = "Optional explicit name for the Terraform remote-state S3 bucket. Defaults to <project>-tfstate-<account_id>-<region>."
  type        = string
  default     = null

  validation {
    condition     = var.state_bucket_name == null || can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.state_bucket_name))
    error_message = "state_bucket_name must be a valid S3 bucket name (3-63 lowercase letters, digits, dots, or hyphens)."
  }
}

variable "domain_name" {
  description = "Optional public domain or hostname for the console (e.g. console.example.test). When null, public Route 53 DNS records, ACM certificate/validation, and SES domain verification are skipped."
  type        = string
  default     = null

  validation {
    condition     = var.domain_name == null || can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.domain_name))
    error_message = "domain_name must be a valid lowercase DNS name without a trailing dot (e.g. console.example.test)."
  }
}

variable "auth_domain_name" {
  description = "Optional additional hostname for Keycloak (added as an ACM Subject Alternative Name). Requires domain_name."
  type        = string
  default     = null

  validation {
    condition     = var.auth_domain_name == null || var.domain_name != null
    error_message = "auth_domain_name requires domain_name to be set."
  }

  validation {
    condition     = var.auth_domain_name == null || can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.auth_domain_name))
    error_message = "auth_domain_name must be a valid lowercase DNS name without a trailing dot (e.g. auth.example.test)."
  }
}

variable "hosted_zone_id" {
  description = "Optional existing Route 53 public hosted zone ID. When domain_name is set and hosted_zone_id is null, a new hosted zone is created; when null and domain_name is null, no Route 53 resources are created."
  type        = string
  default     = null

  validation {
    condition     = var.hosted_zone_id == null || var.domain_name != null
    error_message = "hosted_zone_id requires domain_name to be set."
  }

  validation {
    condition     = var.hosted_zone_id == null || can(regex("^Z[A-Z0-9]+$", var.hosted_zone_id))
    error_message = "hosted_zone_id must match the Route 53 zone ID format (e.g. Z0123456789ABCDEF)."
  }
}

variable "ecr_repositories" {
  description = "Container image repositories kept across demo teardowns (core-api, analytics, web, keycloak, db-init, demo-runner)."
  type        = set(string)
  default     = ["core-api", "analytics", "web", "keycloak", "db-init", "demo-runner"]
}

variable "ecr_max_tagged_images" {
  description = "Maximum number of tagged images retained per ECR repository to bound storage cost."
  type        = number
  default     = 5

  validation {
    condition     = var.ecr_max_tagged_images >= 1 && floor(var.ecr_max_tagged_images) == var.ecr_max_tagged_images
    error_message = "ecr_max_tagged_images must be a positive integer."
  }
}

variable "ses_verified_emails" {
  description = "Optional verified email addresses for SES sandbox recipients (ADR-0011)."
  type        = set(string)
  default     = []
}

variable "github_repository" {
  description = "GitHub repository (owner/name) trusted by the GitHub Actions OIDC plan role."
  type        = string
  default     = "cgsaxto/building-energy-ops"

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$", var.github_repository))
    error_message = "github_repository must be in owner/repo format."
  }
}

variable "github_oidc_allowed_refs" {
  description = "GitHub OIDC subject suffixes permitted to assume the read-only Terraform plan role (defaults to the trusted GitHub Environment 'terraform-plan')."
  type        = list(string)
  default     = ["environment:terraform-plan"]

  validation {
    condition = (
      length(var.github_oidc_allowed_refs) > 0 &&
      alltrue([for ref in var.github_oidc_allowed_refs : !strcontains(ref, "*") && ref != "pull_request"])
    )
    error_message = "github_oidc_allowed_refs must be non-empty, must not contain wildcards ('*'), and must not use unscoped 'pull_request' (use 'environment:<name>' or 'ref:refs/heads/<branch>')."
  }
}

variable "monthly_budget_usd" {
  description = "Monthly AWS Budgets threshold in USD (alerts only; AWS Budgets does not automatically stop charges)."
  type        = number
  default     = 20

  validation {
    condition     = var.monthly_budget_usd > 0
    error_message = "monthly_budget_usd must be greater than 0."
  }
}

variable "budget_alert_emails" {
  description = "Email addresses notified at 50%/80%/100% actual and 100% forecasted monthly spend. Empty skips creating the budget resource."
  type        = set(string)
  default     = []
}

variable "enable_xray_transaction_search" {
  description = "Enable account-level CloudWatch/X-Ray Transaction Search (routes OTLP spans into aws/spans in eu-west-1)."
  type        = bool
  default     = true
}

variable "xray_indexing_percentage" {
  description = "Percentage (0-100) of spans indexed for X-Ray Transaction Search (defaults to 100.0 for low-volume demo traces per ADR-0025)."
  type        = number
  default     = 100.0

  validation {
    condition     = var.xray_indexing_percentage >= 0 && var.xray_indexing_percentage <= 100
    error_message = "xray_indexing_percentage must be between 0 and 100."
  }
}
