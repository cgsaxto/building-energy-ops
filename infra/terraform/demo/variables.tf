variable "aws_region" {
  description = "AWS EU region for the disposable demo stack (ADR-0011 + ADR-0027 allow eu-west-1 Ireland and eu-south-2 Spain/Aragon for EU data residency)."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = contains(["eu-west-1", "eu-south-2"], var.aws_region)
    error_message = "ADR-0011 and ADR-0027 restrict AWS deployments to EU allowlisted regions: eu-west-1 (Ireland) or eu-south-2 (Spain / Aragon)."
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
  description = "Two Availability Zones within var.aws_region for the demo VPC (minimum required by ALB and RDS). When null, defaults to [<aws_region>a, <aws_region>b]."
  type        = list(string)
  default     = null

  validation {
    condition = (
      var.availability_zones == null || (
        length(var.availability_zones) == 2 &&
        length(distinct(var.availability_zones)) == 2 &&
        alltrue([for az in var.availability_zones : can(regex("^${var.aws_region}[a-z]$", az))])
      )
    )
    error_message = "availability_zones must be null or contain exactly 2 distinct Availability Zones within var.aws_region."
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

variable "image_tag" {
  description = "Immutable git commit SHA (7-40 lowercase hex chars) deployed across all ECS images (mutable tags like latest are rejected)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{7,40}$", var.image_tag))
    error_message = "image_tag must be an immutable lowercase hex git commit SHA (7-40 chars); never use mutable tags such as 'latest'."
  }
}

variable "fargate_cpu_architecture" {
  description = "Fargate CPU architecture matching locally built Docker images (ARM64 for Apple Silicon Macs)."
  type        = string
  default     = "ARM64"

  validation {
    condition     = contains(["ARM64", "X86_64"], var.fargate_cpu_architecture)
    error_message = "fargate_cpu_architecture must be ARM64 or X86_64."
  }
}

variable "nginx_resolver_ip" {
  description = "DNS resolver IP for nginx Cloud Map lookups (default 169.254.169.253; switch to vpc_dns_resolver_ip if needed)."
  type        = string
  default     = "169.254.169.253"

  validation {
    condition     = can(cidrnetmask("${var.nginx_resolver_ip}/32"))
    error_message = "nginx_resolver_ip must be a valid IPv4 address."
  }
}

variable "notification_from_email" {
  description = "Verified Amazon SES sender address passed as NOTIFICATION_FROM to core-api."
  type        = string
  default     = "noreply@example.test"

  validation {
    condition     = can(regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", var.notification_from_email))
    error_message = "notification_from_email must be a valid email address."
  }
}

variable "service_desired_counts" {
  description = "Initial desired task counts for the four ECS services (analytics-worker defaults to 0 for scale-from-zero)."
  type = object({
    web              = number
    core_api         = number
    keycloak         = number
    analytics_worker = number
  })
  default = {
    web              = 1
    core_api         = 1
    keycloak         = 1
    analytics_worker = 0
  }
}

variable "enable_execute_command" {
  description = "Enable ECS Exec for operator diagnostics (disabled by default)."
  type        = bool
  default     = false
}

variable "alarm_notification_emails" {
  description = "Optional operator email addresses subscribed to the KMS-encrypted SNS operational alerts topic (empty by default)."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for e in var.alarm_notification_emails : can(regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$", e))])
    error_message = "Every entry in alarm_notification_emails must be a valid email address."
  }
}

variable "enable_import_lag_alarm" {
  description = "Enable ImportLagHigh CloudWatch alarm (disabled by default because the Brightwater demo dataset ends in October 2026)."
  type        = bool
  default     = false
}

variable "enable_telemetry_sidecars" {
  description = "Attach non-essential ADOT Collector sidecars to core-api and analytics-worker tasks (Step 6)."
  type        = bool
  default     = true
}

variable "adot_collector_image" {
  description = "Pinned multi-arch ADOT Collector image URI (never :latest)."
  type        = string
  default     = "public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0"

  validation {
    condition     = can(regex("^[^\\s]+:v[0-9]+\\.[0-9]+\\.[0-9]+$", var.adot_collector_image))
    error_message = "adot_collector_image must be pinned to an explicit semantic version tag (e.g. :v0.47.0), never :latest."
  }
}

variable "log_retention_days" {
  description = "CloudWatch Log Group retention in days for disposable demo workloads (7 or 14 days per Step 6)."
  type        = number
  default     = 14

  validation {
    condition     = contains([7, 14], var.log_retention_days)
    error_message = "log_retention_days must be 7 or 14 days to bound demo CloudWatch Logs storage cost."
  }
}

variable "enable_promql_app_alarms" {
  description = "Enable NFR-05 CloudWatch PromQL alarms over CloudWatch OTLP metrics (disable only if switching to awsemf fallback)."
  type        = bool
  default     = true
}
