output "alerts_topic_arn" {
  description = "ARN of the KMS-encrypted SNS topic receiving operational CloudWatch alarm notifications."
  value       = aws_sns_topic.alerts.arn
}

output "operational_alarm_names" {
  description = "Map of active operational CloudWatch alarm names (SQS age/DLQ + NFR-05 PromQL alarms; excludes scaling alarms and disabled ImportLagHigh)."
  value = merge(
    {
      sqs_requests_age_high = aws_cloudwatch_metric_alarm.sqs_requests_age_high.alarm_name
      sqs_results_age_high  = aws_cloudwatch_metric_alarm.sqs_results_age_high.alarm_name
      analysis_requests_dlq = aws_cloudwatch_metric_alarm.sqs_dlq_messages["analysis_requests_dlq"].alarm_name
      analysis_results_dlq  = aws_cloudwatch_metric_alarm.sqs_dlq_messages["analysis_results_dlq"].alarm_name
    },
    var.enable_promql_app_alarms ? {
      analysis_jobs_stuck   = aws_cloudwatch_metric_alarm.analysis_jobs_stuck[0].alarm_name
      analysis_jobs_failing = aws_cloudwatch_metric_alarm.analysis_jobs_failing[0].alarm_name
      case_sla_breached     = aws_cloudwatch_metric_alarm.case_sla_breached[0].alarm_name
    } : {},
    var.enable_import_lag_alarm ? {
      import_lag_high = aws_cloudwatch_metric_alarm.import_lag_high[0].alarm_name
    } : {}
  )
}

output "import_lag_alarm_enabled" {
  description = "Whether the ImportLagHigh CloudWatch alarm is enabled (false by default for the Oct 2026 demo dataset)."
  value       = var.enable_import_lag_alarm
}
