variable "name_prefix" {
  description = "Short lowercase prefix for disposable demo ECS resources."
  type        = string

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,22}$", var.name_prefix))
    error_message = "name_prefix must be 2-23 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "project_name" {
  description = "Project prefix matching persistent/kms.tf CloudWatch Logs encryption context (/energyops/*)."
  type        = string
  default     = "energyops"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,24}$", var.project_name))
    error_message = "project_name must be 2-25 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "environment" {
  description = "Short lowercase environment label (e.g. demo)."
  type        = string
  default     = "demo"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,15}$", var.environment))
    error_message = "environment must be 2-16 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "aws_region" {
  description = "AWS EU region allowlisted per ADR-0011 and ADR-0027 (eu-west-1 or eu-south-2)."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = contains(["eu-west-1", "eu-south-2"], var.aws_region)
    error_message = "ADR-0011 and ADR-0027 restrict AWS deployments to EU allowlisted regions: eu-west-1 (Ireland) or eu-south-2 (Spain / Aragon)."
  }
}

variable "kms_key_arn" {
  description = "ARN of the shared persistent KMS key encrypting CloudWatch Log Groups."
  type        = string

  validation {
    condition     = can(regex("^arn:aws:kms:${var.aws_region}:[0-9]{12}:key/.+$", var.kms_key_arn))
    error_message = "kms_key_arn must be a valid KMS key ARN in var.aws_region."
  }
}

variable "ecr_repository_urls" {
  description = "Map of ECR repository URLs owned by infra/terraform/persistent (must include core-api, analytics, web, keycloak, db-init, demo-runner)."
  type        = map(string)

  validation {
    condition     = alltrue([for k in ["core-api", "analytics", "web", "keycloak", "db-init", "demo-runner"] : contains(keys(var.ecr_repository_urls), k)])
    error_message = "ecr_repository_urls must provide URLs for core-api, analytics, web, keycloak, db-init, and demo-runner."
  }
}

variable "image_tag" {
  description = "Immutable git commit SHA (7-40 lowercase hex chars) deployed across all service images (mutable tags like latest/main are rejected)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{7,40}$", var.image_tag))
    error_message = "image_tag must be an immutable lowercase hex git commit SHA (7-40 chars); never use mutable tags such as 'latest'."
  }
}

variable "fargate_cpu_architecture" {
  description = "Fargate CPU architecture matching locally built Docker images (ARM64 for Apple Silicon Macs; ~20% lower Fargate cost)."
  type        = string
  default     = "ARM64"

  validation {
    condition     = contains(["ARM64", "X86_64"], var.fargate_cpu_architecture)
    error_message = "fargate_cpu_architecture must be ARM64 or X86_64."
  }
}

variable "public_subnet_ids" {
  description = "Two public subnet IDs from modules/network (ADR-0026: Fargate runs in public subnets with assign_public_ip = true and zero public SG ingress)."
  type        = list(string)

  validation {
    condition     = length(var.public_subnet_ids) == 2
    error_message = "public_subnet_ids must contain exactly 2 subnet IDs."
  }
}

variable "security_group_ids" {
  description = "Map of tier Security Group IDs from modules/network."
  type        = map(string)

  validation {
    condition     = alltrue([for k in ["web", "core-api", "keycloak", "analytics-worker", "db-init", "demo-runner"] : contains(keys(var.security_group_ids), k)])
    error_message = "security_group_ids must provide web, core-api, keycloak, analytics-worker, db-init, and demo-runner Security Groups."
  }
}

variable "target_group_arns" {
  description = "Map of ALB Target Group ARNs from modules/network (web, keycloak)."
  type        = map(string)

  validation {
    condition     = contains(keys(var.target_group_arns), "web") && contains(keys(var.target_group_arns), "keycloak")
    error_message = "target_group_arns must provide web and keycloak."
  }
}

variable "cloudmap_service_arns" {
  description = "Map of Cloud Map service ARNs from modules/network (core-api, keycloak)."
  type        = map(string)

  validation {
    condition     = contains(keys(var.cloudmap_service_arns), "core-api") && contains(keys(var.cloudmap_service_arns), "keycloak")
    error_message = "cloudmap_service_arns must provide core-api and keycloak."
  }
}

variable "core_api_internal_url" {
  description = "Cloud Map FQDN URL for nginx CORE_API_URL (e.g. http://core-api.energyops.internal:8080)."
  type        = string
}

variable "keycloak_internal_url" {
  description = "Cloud Map FQDN URL for core-api internal JWKS resolution (e.g. http://keycloak.energyops.internal:8080)."
  type        = string
}

variable "nginx_resolver_ip" {
  description = "DNS resolver IP for nginx dynamic Cloud Map lookups (defaults to 169.254.169.253; switch to network.vpc_dns_resolver_ip if needed)."
  type        = string
  default     = "169.254.169.253"

  validation {
    condition     = can(cidrnetmask("${var.nginx_resolver_ip}/32"))
    error_message = "nginx_resolver_ip must be a valid IPv4 address."
  }
}

variable "console_domain_name" {
  description = "Public HTTPS console domain from persistent state (null uses non-routable console.example.test placeholder for zero-spend validation)."
  type        = string
  default     = null
}

variable "auth_domain_name" {
  description = "Public HTTPS Keycloak domain from persistent state (null uses non-routable auth.example.test placeholder for zero-spend validation)."
  type        = string
  default     = null
}

variable "app_bucket_name" {
  description = "Disposable application S3 bucket name from modules/data."
  type        = string
}

variable "rds_address" {
  description = "RDS PostgreSQL 17 hostname from modules/data."
  type        = string
}

variable "rds_port" {
  description = "RDS PostgreSQL 17 port from modules/data."
  type        = number
  default     = 5432
}

variable "rds_master_user_secret_arn" {
  description = "ARN of the RDS-managed master password secret from modules/data (used strictly by db-init)."
  type        = string
  default     = null
}

variable "app_secret_arns" {
  description = "Map of Secrets Manager ARNs from modules/data (db_owner, db_app, db_keycloak, keycloak_admin, keycloak_clients, ses_smtp)."
  type        = map(string)

  validation {
    condition     = alltrue([for k in ["db_owner", "db_app", "db_keycloak", "keycloak_admin", "keycloak_clients", "ses_smtp"] : contains(keys(var.app_secret_arns), k)])
    error_message = "app_secret_arns must provide all 6 application secret ARNs."
  }
}

variable "task_role_arns" {
  description = "Map of least-privilege ECS task role ARNs from modules/data."
  type        = map(string)

  validation {
    condition     = alltrue([for k in ["web", "core-api", "keycloak", "analytics-worker", "db-init", "demo-runner"] : contains(keys(var.task_role_arns), k)])
    error_message = "task_role_arns must provide web, core-api, keycloak, analytics-worker, db-init, and demo-runner."
  }
}

variable "execution_role_arns" {
  description = "Map of per-service scoped ECS task execution role ARNs from modules/data."
  type        = map(string)

  validation {
    condition     = alltrue([for k in ["web", "core-api", "keycloak", "analytics-worker", "db-init", "demo-runner"] : contains(keys(var.execution_role_arns), k)])
    error_message = "execution_role_arns must provide web, core-api, keycloak, analytics-worker, db-init, and demo-runner."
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

variable "ses_smtp_host" {
  description = "Optional Amazon SES SMTP endpoint hostname (defaults to email-smtp.<aws_region>.amazonaws.com)."
  type        = string
  default     = null
}

variable "rds_ca_bundle_path" {
  description = "Optional container path to the AWS RDS CA bundle for sslmode=verify-full (defaults to /etc/ssl/certs/aws-rds-<aws_region>-bundle.pem)."
  type        = string
  default     = null
}

variable "ses_smtp_port" {
  description = "Amazon SES SMTP STARTTLS port (587 recommended)."
  type        = number
  default     = 587

  validation {
    condition     = contains([587, 2587, 465, 2465], var.ses_smtp_port)
    error_message = "ses_smtp_port must be a supported Amazon SES TLS port (587, 2587, 465, or 2465)."
  }
}

variable "service_desired_counts" {
  description = "Initial desired task counts per ECS service (analytics-worker defaults to 0 for scale-from-zero)."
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

  validation {
    condition = (
      var.service_desired_counts.web >= 0 &&
      var.service_desired_counts.core_api >= 0 &&
      var.service_desired_counts.keycloak >= 0 &&
      var.service_desired_counts.analytics_worker >= 0
    )
    error_message = "All desired task counts must be non-negative."
  }
}

variable "log_retention_days" {
  description = "CloudWatch Log Group retention in days."
  type        = number
  default     = 14

  validation {
    condition     = contains([1, 3, 5, 7, 14, 30, 60, 90], var.log_retention_days)
    error_message = "log_retention_days must be a valid CloudWatch retention period (1-90 days)."
  }
}

variable "enable_execute_command" {
  description = "Enable ECS Exec for operator diagnostics (e.g. kcadm.sh password setup or Step 4 port 8081 probe). Disabled by default."
  type        = bool
  default     = false
}

variable "enable_container_insights" {
  description = "Enable ECS Container Insights on the cluster (configurable for Step 5 observability)."
  type        = bool
  default     = false
}

variable "request_queue_name" {
  description = "SQS queue name monitored by analytics-worker scale-from-zero CloudWatch alarms."
  type        = string
  default     = "analysis-requests"

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{1,80}$", var.request_queue_name))
    error_message = "request_queue_name must be a valid SQS queue name (1-80 alphanumeric, hyphen, or underscore characters)."
  }
}

variable "worker_min_capacity" {
  description = "Minimum ECS desired task count for analytics-worker (0 enables scale-to-zero)."
  type        = number
  default     = 0

  validation {
    condition     = var.worker_min_capacity == 0
    error_message = "worker_min_capacity must be 0 so analytics-worker scales to zero when idle."
  }
}

variable "worker_max_capacity" {
  description = "Maximum ECS desired task count for analytics-worker (Step 5 caps capacity at 1)."
  type        = number
  default     = 1

  validation {
    condition     = var.worker_max_capacity >= 1 && var.worker_max_capacity <= 10
    error_message = "worker_max_capacity must be between 1 and 10."
  }
}

variable "worker_scale_out_evaluation_periods" {
  description = "Consecutive 1-minute periods with visible messages >= 1 required to scale analytics-worker from 0 to 1."
  type        = number
  default     = 1

  validation {
    condition     = var.worker_scale_out_evaluation_periods >= 1 && var.worker_scale_out_evaluation_periods <= 60
    error_message = "worker_scale_out_evaluation_periods must be between 1 and 60 minutes."
  }
}

variable "worker_scale_in_evaluation_periods" {
  description = "Consecutive 1-minute periods with visible + in-flight messages == 0 required to scale analytics-worker from 1 to 0."
  type        = number
  default     = 15

  validation {
    condition     = var.worker_scale_in_evaluation_periods >= 5 && var.worker_scale_in_evaluation_periods <= 120
    error_message = "worker_scale_in_evaluation_periods must be between 5 and 120 minutes."
  }
}

variable "worker_scaling_cooldown_seconds" {
  description = "Cooldown in seconds after an analytics-worker Step Scaling activity."
  type        = number
  default     = 60

  validation {
    condition     = var.worker_scaling_cooldown_seconds >= 0 && var.worker_scaling_cooldown_seconds <= 3600
    error_message = "worker_scaling_cooldown_seconds must be between 0 and 3600 seconds."
  }
}

variable "enable_telemetry_sidecars" {
  description = "Attach non-essential ADOT Collector sidecars to core-api and analytics-worker tasks (Step 6)."
  type        = bool
  default     = true
}

variable "adot_collector_image" {
  description = "Pinned multi-arch (linux/arm64 + linux/amd64) ADOT Collector image URI (never use :latest)."
  type        = string
  default     = "public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0"

  validation {
    condition     = can(regex("^[^\\s]+:v[0-9]+\\.[0-9]+\\.[0-9]+$", var.adot_collector_image))
    error_message = "adot_collector_image must be pinned to an explicit semantic version tag (e.g. :v0.47.0), never :latest."
  }
}
