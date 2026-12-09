variable "name_prefix" {
  description = "Short lowercase prefix for disposable demo observability resources."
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
  description = "ARN of the shared persistent KMS CMK encrypting the SNS alerts topic (must allow cloudwatch.amazonaws.com)."
  type        = string

  validation {
    condition     = can(regex("^arn:aws:kms:${var.aws_region}:[0-9]{12}:key/.+$", var.kms_key_arn))
    error_message = "kms_key_arn must be a valid KMS key ARN in var.aws_region."
  }
}

variable "sqs_queue_names" {
  description = "Map of SQS queue names from modules/data (analysis_requests, analysis_requests_dlq, analysis_results, analysis_results_dlq)."
  type        = map(string)

  validation {
    condition = alltrue([
      for k in ["analysis_requests", "analysis_requests_dlq", "analysis_results", "analysis_results_dlq"] :
      contains(keys(var.sqs_queue_names), k) && can(regex("^[A-Za-z0-9_-]{1,80}$", var.sqs_queue_names[k]))
    ])
    error_message = "sqs_queue_names must provide valid SQS names for analysis_requests, analysis_requests_dlq, analysis_results, and analysis_results_dlq."
  }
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

variable "oldest_message_age_threshold_seconds" {
  description = "Age threshold in seconds for SQS ApproximateAgeOfOldestMessage operational alarms (default: 1800 s = 30 min)."
  type        = number
  default     = 1800

  validation {
    condition     = var.oldest_message_age_threshold_seconds >= 300 && var.oldest_message_age_threshold_seconds <= 86400
    error_message = "oldest_message_age_threshold_seconds must be between 300 (5 min) and 86400 (24 h)."
  }
}

variable "enable_promql_app_alarms" {
  description = "Enable NFR-05 CloudWatch PromQL alarms over CloudWatch OTLP metrics (AnalysisJobsStuck, AnalysisJobsFailing, CaseSlaBreached). Set false only if adopting the awsemf fallback."
  type        = bool
  default     = true
}

variable "enable_import_lag_alarm" {
  description = "Enable ImportLagHigh PromQL CloudWatch alarm. Disabled by default (false) because the Brightwater demo dataset ends in October 2026; set true only on live daily HDF feeds."
  type        = bool
  default     = false
}

variable "import_lag_threshold_seconds" {
  description = "ImportLagHigh threshold in seconds when enabled (default: 172800 s = 48 h, matching infra/compose/prometheus/rules.yml)."
  type        = number
  default     = 172800

  validation {
    condition     = var.import_lag_threshold_seconds >= 3600
    error_message = "import_lag_threshold_seconds must be at least 3600 seconds (1 hour)."
  }
}
