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

variable "vpc_cidr" {
  description = "IPv4 /16 CIDR block for the disposable demo VPC (ADR-0026)."
  type        = string
  default     = "10.42.0.0/16"

  validation {
    condition     = can(cidrnetmask(var.vpc_cidr)) && endswith(var.vpc_cidr, "/16")
    error_message = "vpc_cidr must be a valid IPv4 /16 CIDR block (e.g. 10.42.0.0/16)."
  }
}

variable "availability_zones" {
  description = "Two eu-west-1 Availability Zones for the demo VPC (minimum required by ALB and RDS)."
  type        = list(string)
  default     = ["eu-west-1a", "eu-west-1b"]

  validation {
    condition = (
      length(var.availability_zones) == 2 &&
      length(distinct(var.availability_zones)) == 2 &&
      alltrue([for az in var.availability_zones : can(regex("^eu-west-1[a-z]$", az))])
    )
    error_message = "availability_zones must contain exactly 2 distinct eu-west-1 Availability Zones."
  }
}

variable "alb_ingress_cidrs" {
  description = "IPv4 CIDRs allowed to reach the public ALB on ports 443 and 80 (narrow to operator /32 during live demos if desired)."
  type        = list(string)
  default     = ["0.0.0.0/0"]

  validation {
    condition     = length(var.alb_ingress_cidrs) > 0 && alltrue([for c in var.alb_ingress_cidrs : can(cidrnetmask(c))])
    error_message = "alb_ingress_cidrs must be a non-empty list of valid IPv4 CIDR blocks."
  }
}

variable "cloudmap_namespace" {
  description = "Private DNS namespace registered in AWS Cloud Map for internal service discovery (ADR-0026)."
  type        = string
  default     = "energyops.internal"

  validation {
    condition     = can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.cloudmap_namespace))
    error_message = "cloudmap_namespace must be a valid lowercase DNS name without a trailing dot."
  }
}

variable "app_bucket_name" {
  description = "Optional explicit name for the disposable application S3 bucket (defaults to <project>-<env>-data-<account_id>-<region>)."
  type        = string
  default     = null

  validation {
    condition     = var.app_bucket_name == null || can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.app_bucket_name))
    error_message = "app_bucket_name must be a valid S3 bucket name (3-63 lowercase letters, digits, dots, or hyphens)."
  }
}

variable "rds_instance_class" {
  description = "RDS PostgreSQL 17 instance class (ADR-0011 uses db.t4g.micro)."
  type        = string
  default     = "db.t4g.micro"

  validation {
    condition     = can(regex("^db\\.[a-z0-9]+\\.[a-z0-9]+$", var.rds_instance_class))
    error_message = "rds_instance_class must be a valid RDS instance class."
  }
}

variable "rds_engine_version" {
  description = "RDS PostgreSQL 17 engine version."
  type        = string
  default     = "17.4"

  validation {
    condition     = can(regex("^17(\\.[0-9]+)?$", var.rds_engine_version))
    error_message = "rds_engine_version must target PostgreSQL 17."
  }
}

variable "allow_task_role_assumption_principal_arns" {
  description = "Optional IAM role ARNs temporarily permitted to assume core-api/analytics-worker task roles during live Step 3 IAM testing."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for arn in var.allow_task_role_assumption_principal_arns : can(regex("^arn:aws:iam::[0-9]{12}:role/.+$", arn))])
    error_message = "Each entry in allow_task_role_assumption_principal_arns must be a specific IAM role ARN (no wildcards)."
  }
}
