variable "aws_region" {
  description = "AWS region for the disposable demo stack (ADR-0011 locks deployment to eu-west-1 for EU data residency)."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = var.aws_region == "eu-west-1"
    error_message = "ADR-0011 restricts AWS deployments to eu-west-1 (Ireland) for EU data residency."
  }
}

variable "project_name" {
  description = "Short lowercase prefix shared across naming and Resource Groups tag queries."
  type        = string
  default     = "energyops"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,24}$", var.project_name))
    error_message = "project_name must be 2-25 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "environment" {
  description = "Short lowercase environment label for this disposable stack."
  type        = string
  default     = "demo"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,15}$", var.environment))
    error_message = "environment must be 2-16 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "github_repository" {
  description = "GitHub repository (owner/name) recorded in default AWS resource tags."
  type        = string
  default     = "cgsaxto/building-energy-ops"

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$", var.github_repository))
    error_message = "github_repository must be in owner/repo format."
  }
}

variable "persistent_state_bucket" {
  description = "Name of the S3 bucket created by infra/terraform/persistent holding its remote state."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.persistent_state_bucket))
    error_message = "persistent_state_bucket must be a valid S3 bucket name (3-63 lowercase letters, digits, dots, or hyphens)."
  }
}

variable "persistent_state_key" {
  description = "S3 object key for the persistent stack's remote state (must differ from demo/terraform.tfstate)."
  type        = string
  default     = "persistent/terraform.tfstate"

  validation {
    condition     = var.persistent_state_key != "demo/terraform.tfstate"
    error_message = "persistent_state_key must not collide with demo/terraform.tfstate."
  }

  validation {
    condition     = can(regex("^[^/].*\\.tfstate$", var.persistent_state_key))
    error_message = "persistent_state_key must be a relative S3 key ending in .tfstate."
  }
}
