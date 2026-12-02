# Operational CloudWatch Alarms for the asynchronous analysis pipeline (ADR-0005, ADR-0025).
#
# Scale-from-zero design principles:
# - NEVER alarm simply because analytics-worker has 0 running tasks or emits no metrics
#   (unlike local Compose Prometheus ScrapeTargetDown / AnalysisWorkerStalled).
# - Alarm on queue outcomes instead: oldest message age > 30 min OR any message in either DLQ.
# - BOTH age and DLQ alarms are mandatory: standard SQS queues stop including a message in
#   ApproximateAgeOfOldestMessage once it has been received >3 times without deletion, whereas
#   our redrive policy sets maxReceiveCount = 5 (modules/data/sqs.tf). Receives 4-5 therefore
#   create a temporary age blind spot that the DLQ alarms catch permanently on redrive.
# - Every alarm sets treat_missing_data = "notBreaching" so empty queues never raise false alarms.
# - ImportLagHigh is disabled by default (enable_import_lag_alarm = false) because the Brightwater
#   demo dataset ends in October 2026.

locals {
  dlq_queues = {
    analysis_requests_dlq = var.sqs_queue_names["analysis_requests_dlq"]
    analysis_results_dlq  = var.sqs_queue_names["analysis_results_dlq"]
  }
}

resource "aws_cloudwatch_metric_alarm" "sqs_requests_age_high" {
  alarm_name          = "${var.name_prefix}-sqs-requests-age-high"
  alarm_description   = "Oldest message on ${var.sqs_queue_names["analysis_requests"]} exceeded ${var.oldest_message_age_threshold_seconds}s (30 min): analytics-worker may be failing to scale out or process jobs."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateAgeOfOldestMessage"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  datapoints_to_alarm = 1
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.oldest_message_age_threshold_seconds
  treat_missing_data  = "notBreaching"

  dimensions = {
    QueueName = var.sqs_queue_names["analysis_requests"]
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
  ok_actions    = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "sqs_results_age_high" {
  alarm_name          = "${var.name_prefix}-sqs-results-age-high"
  alarm_description   = "Oldest message on ${var.sqs_queue_names["analysis_results"]} exceeded ${var.oldest_message_age_threshold_seconds}s (30 min): core-api results consumer may be stalled."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateAgeOfOldestMessage"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  datapoints_to_alarm = 1
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.oldest_message_age_threshold_seconds
  treat_missing_data  = "notBreaching"

  dimensions = {
    QueueName = var.sqs_queue_names["analysis_results"]
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
  ok_actions    = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "sqs_dlq_messages" {
  for_each = local.dlq_queues

  alarm_name          = "${var.name_prefix}-sqs-${replace(each.key, "_", "-")}-messages"
  alarm_description   = "Dead-letter queue ${each.value} has >= 1 message after exhausting maxReceiveCount = 5 retries (covers the SQS >3-receive ApproximateAgeOfOldestMessage blind spot)."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  datapoints_to_alarm = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"

  dimensions = {
    QueueName = each.value
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
  ok_actions    = [aws_sns_topic.alerts.arn]
}

# Disabled by default for the October 2026 Brightwater demo dataset (enable_import_lag_alarm = false).
resource "aws_cloudwatch_metric_alarm" "import_lag_high" {
  count = var.enable_import_lag_alarm ? 1 : 0

  alarm_name          = "${var.name_prefix}-import-lag-high"
  alarm_description   = "Building meter data import lag exceeded ${var.import_lag_threshold_seconds}s (48 h) for 1 hour (disabled on static demo data)."
  namespace           = var.import_lag_metric_namespace
  metric_name         = "energyops_import_lag_seconds"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 12
  datapoints_to_alarm = 12
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.import_lag_threshold_seconds
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]
  ok_actions    = [aws_sns_topic.alerts.arn]
}
