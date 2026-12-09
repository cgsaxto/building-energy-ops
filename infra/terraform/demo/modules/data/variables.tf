variable "name_prefix" {
  description = "Short lowercase prefix for disposable demo data and IAM resources."
  type        = string

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,22}$", var.name_prefix))
    error_message = "name_prefix must be 2-23 lowercase letters, digits, or hyphens starting with a letter."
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
  description = "ARN of the shared customer-managed KMS key owned by infra/terraform/persistent."
  type        = string

  validation {
    condition     = can(regex("^arn:aws:kms:${var.aws_region}:[0-9]{12}:key/.+$", var.kms_key_arn))
    error_message = "kms_key_arn must be a valid KMS key ARN in var.aws_region."
  }
}

variable "private_subnet_ids" {
  description = "Two private subnet IDs from modules/network for the RDS PostgreSQL 17 DB Subnet Group."
  type        = list(string)

  validation {
    condition     = length(var.private_subnet_ids) == 2
    error_message = "private_subnet_ids must contain exactly 2 private subnet IDs across 2 AZs."
  }
}

variable "rds_security_group_id" {
  description = "ID of the private RDS Security Group from modules/network."
  type        = string
}

variable "app_bucket_name" {
  description = "Optional explicit name for the disposable application S3 bucket. Defaults to <name_prefix>-data-<account_id>-<region>."
  type        = string
  default     = null

  validation {
    condition     = var.app_bucket_name == null || can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.app_bucket_name))
    error_message = "app_bucket_name must be a valid S3 bucket name (3-63 lowercase letters, digits, dots, or hyphens)."
  }
}

variable "rds_instance_class" {
  description = "RDS PostgreSQL instance class (ADR-0011 uses db.t4g.micro)."
  type        = string
  default     = "db.t4g.micro"

  validation {
    condition     = can(regex("^db\\.[a-z0-9]+\\.[a-z0-9]+$", var.rds_instance_class))
    error_message = "rds_instance_class must be a valid RDS instance class (e.g. db.t4g.micro)."
  }
}

variable "rds_engine_version" {
  description = "RDS PostgreSQL 17 engine version (ADR-0008 and ADR-0011)."
  type        = string
  default     = "17.4"

  validation {
    condition     = can(regex("^17(\\.[0-9]+)?$", var.rds_engine_version))
    error_message = "rds_engine_version must target PostgreSQL 17."
  }
}

variable "rds_allocated_storage_gb" {
  description = "Initial RDS gp3 storage allocation in GiB."
  type        = number
  default     = 20

  validation {
    condition     = var.rds_allocated_storage_gb >= 20 && var.rds_allocated_storage_gb <= 100 && floor(var.rds_allocated_storage_gb) == var.rds_allocated_storage_gb
    error_message = "rds_allocated_storage_gb must be an integer between 20 and 100 GiB."
  }
}

variable "rds_backup_retention_days" {
  description = "Automated RDS backup retention in days (ADR-0011 specifies 7 days)."
  type        = number
  default     = 7

  validation {
    condition     = var.rds_backup_retention_days >= 1 && var.rds_backup_retention_days <= 35 && floor(var.rds_backup_retention_days) == var.rds_backup_retention_days
    error_message = "rds_backup_retention_days must be an integer between 1 and 35."
  }
}

variable "rds_ca_cert_identifier" {
  description = "AWS RDS server CA certificate identifier used for TLS verification (sslmode=verify-full)."
  type        = string
  default     = "rds-ca-rsa2048-g1"
}

variable "request_queue_name" {
  description = "Name of the SQS analysis-requests queue (its DLQ is strictly <name>-dlq per AnalysisMetrics.java)."
  type        = string
  default     = "analysis-requests"

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{1,76}$", var.request_queue_name))
    error_message = "request_queue_name must be 1-76 alphanumeric, hyphen, or underscore characters (leaving room for -dlq)."
  }
}

variable "result_queue_name" {
  description = "Name of the SQS analysis-results queue (its DLQ is strictly <name>-dlq per AnalysisMetrics.java)."
  type        = string
  default     = "analysis-results"

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{1,76}$", var.result_queue_name))
    error_message = "result_queue_name must be 1-76 alphanumeric, hyphen, or underscore characters (leaving room for -dlq)."
  }
}

variable "allow_task_role_assumption_principal_arns" {
  description = "Optional IAM principal ARNs (e.g. operator SSO role) temporarily allowed to assume core-api/analytics-worker task roles when running live IAM verification tests. Empty by default."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for arn in var.allow_task_role_assumption_principal_arns : can(regex("^arn:aws:iam::[0-9]{12}:role/.+$", arn))])
    error_message = "Each entry in allow_task_role_assumption_principal_arns must be a specific IAM role ARN (no wildcards)."
  }
}
