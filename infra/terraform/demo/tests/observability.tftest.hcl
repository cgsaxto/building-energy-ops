mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
      arn        = "arn:aws:sts::123456789012:assumed-role/AWSReservedSSO_Admin/local-test"
      user_id    = "AROAEXAMPLE:local-test"
    }
  }

  mock_resource "aws_sns_topic" {
    defaults = {
      arn = "arn:aws:sns:eu-west-1:123456789012:energyops-demo-alerts"
    }
  }
}

variables {
  name_prefix = "energyops-demo"
  kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
  sqs_queue_names = {
    analysis_requests     = "analysis-requests"
    analysis_requests_dlq = "analysis-requests-dlq"
    analysis_results      = "analysis-results"
    analysis_results_dlq  = "analysis-results-dlq"
  }
}

run "observability_module_enforces_step5_alarm_invariants_and_destroys_cleanly" {
  command = apply

  module {
    source = "./modules/observability"
  }

  # 1. KMS-encrypted SNS topic with scoped CloudWatch publish + non-TLS deny policy; 0 email subs by default
  assert {
    condition = (
      aws_sns_topic.alerts.name == "energyops-demo-alerts" &&
      aws_sns_topic.alerts.kms_master_key_id == var.kms_key_arn &&
      strcontains(aws_sns_topic_policy.alerts.policy, "cloudwatch.amazonaws.com") &&
      strcontains(aws_sns_topic_policy.alerts.policy, "aws:SourceAccount") &&
      strcontains(aws_sns_topic_policy.alerts.policy, "arn:aws:cloudwatch:eu-west-1:123456789012:alarm:*") &&
      strcontains(aws_sns_topic_policy.alerts.policy, "DenyInsecureTransport") &&
      strcontains(aws_sns_topic_policy.alerts.policy, "aws:SecureTransport") &&
      length(aws_sns_topic_subscription.email) == 0
    )
    error_message = "Alerts SNS topic must use shared KMS CMK, scope CloudWatch publish with SourceAccount/SourceArn, deny non-TLS, and skip email subscriptions when list is empty."
  }

  # 2. Both analysis-requests and analysis-results oldest message age > 30 min (1800 s), notBreaching
  assert {
    condition = (
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.namespace == "AWS/SQS" &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.metric_name == "ApproximateAgeOfOldestMessage" &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.dimensions["QueueName"] == "analysis-requests" &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.statistic == "Maximum" &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.comparison_operator == "GreaterThanThreshold" &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.threshold == 1800 &&
      aws_cloudwatch_metric_alarm.sqs_requests_age_high.treat_missing_data == "notBreaching" &&
      contains(aws_cloudwatch_metric_alarm.sqs_requests_age_high.alarm_actions, aws_sns_topic.alerts.arn) &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.namespace == "AWS/SQS" &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.metric_name == "ApproximateAgeOfOldestMessage" &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.dimensions["QueueName"] == "analysis-results" &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.statistic == "Maximum" &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.comparison_operator == "GreaterThanThreshold" &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.threshold == 1800 &&
      aws_cloudwatch_metric_alarm.sqs_results_age_high.treat_missing_data == "notBreaching" &&
      contains(aws_cloudwatch_metric_alarm.sqs_results_age_high.alarm_actions, aws_sns_topic.alerts.arn)
    )
    error_message = "Both analysis-requests and analysis-results must alarm when ApproximateAgeOfOldestMessage > 1800s with treat_missing_data = notBreaching."
  }

  # 3. Both DLQs alarm on >= 1 visible message (covers SQS >3-receive ApproximateAgeOfOldestMessage blind spot), notBreaching
  assert {
    condition = (
      length(aws_cloudwatch_metric_alarm.sqs_dlq_messages) == 2 &&
      aws_cloudwatch_metric_alarm.sqs_dlq_messages["analysis_requests_dlq"].dimensions["QueueName"] == "analysis-requests-dlq" &&
      aws_cloudwatch_metric_alarm.sqs_dlq_messages["analysis_results_dlq"].dimensions["QueueName"] == "analysis-results-dlq" &&
      alltrue([
        for a in aws_cloudwatch_metric_alarm.sqs_dlq_messages : (
          a.namespace == "AWS/SQS" &&
          a.metric_name == "ApproximateNumberOfMessagesVisible" &&
          a.statistic == "Maximum" &&
          a.comparison_operator == "GreaterThanOrEqualToThreshold" &&
          a.threshold == 1 &&
          a.treat_missing_data == "notBreaching" &&
          contains(a.alarm_actions, aws_sns_topic.alerts.arn)
        )
      ])
    )
    error_message = "Both DLQs must alarm when ApproximateNumberOfMessagesVisible >= 1 with treat_missing_data = notBreaching."
  }

  # 4. Step 6 NFR-05 PromQL alarms active (AnalysisJobsStuck, AnalysisJobsFailing, CaseSlaBreached);
  #    ImportLagHigh disabled by default (demo data stops in Oct 2026); zero alarms on worker RunningTaskCount or missing worker metrics
  assert {
    condition = (
      length(aws_cloudwatch_metric_alarm.analysis_jobs_stuck) == 1 &&
      aws_cloudwatch_metric_alarm.analysis_jobs_stuck[0].evaluation_interval == 60 &&
      aws_cloudwatch_metric_alarm.analysis_jobs_stuck[0].evaluation_criteria[0].promql_criteria[0].query == "max(energyops_analysis_jobs_stuck) > 0" &&
      aws_cloudwatch_metric_alarm.analysis_jobs_stuck[0].evaluation_criteria[0].promql_criteria[0].pending_period == 600 &&
      length(aws_cloudwatch_metric_alarm.analysis_jobs_failing) == 1 &&
      strcontains(aws_cloudwatch_metric_alarm.analysis_jobs_failing[0].evaluation_criteria[0].promql_criteria[0].query, "energyops_analysis_job_duration_seconds_count") &&
      length(aws_cloudwatch_metric_alarm.case_sla_breached) == 1 &&
      strcontains(aws_cloudwatch_metric_alarm.case_sla_breached[0].evaluation_criteria[0].promql_criteria[0].query, "energyops_cases_open") &&
      aws_cloudwatch_metric_alarm.case_sla_breached[0].evaluation_criteria[0].promql_criteria[0].pending_period == 900 &&
      length(aws_cloudwatch_metric_alarm.import_lag_high) == 0 &&
      output.import_lag_alarm_enabled == false &&
      length(output.operational_alarm_names) == 7 &&
      !contains(keys(output.operational_alarm_names), "import_lag_high")
    )
    error_message = "NFR-05 PromQL alarms (stuck, failing, SLA breached) must be active alongside the 4 SQS alarms, while ImportLagHigh stays disabled by default and zero worker-count/heartbeat alarms exist."
  }
}

run "observability_module_supports_email_subscriptions_and_optional_import_lag_alarm" {
  command = plan

  module {
    source = "./modules/observability"
  }

  variables {
    alarm_notification_emails = ["ops@example.test"]
    enable_import_lag_alarm   = true
  }

  assert {
    condition = (
      length(aws_sns_topic_subscription.email) == 1 &&
      aws_sns_topic_subscription.email["ops@example.test"].protocol == "email" &&
      length(aws_cloudwatch_metric_alarm.import_lag_high) == 1 &&
      aws_cloudwatch_metric_alarm.import_lag_high[0].evaluation_interval == 300 &&
      aws_cloudwatch_metric_alarm.import_lag_high[0].evaluation_criteria[0].promql_criteria[0].query == "max by (building) (energyops_import_lag_seconds) > 172800" &&
      aws_cloudwatch_metric_alarm.import_lag_high[0].evaluation_criteria[0].promql_criteria[0].pending_period == 3600 &&
      output.import_lag_alarm_enabled == true &&
      length(output.operational_alarm_names) == 8
    )
    error_message = "Opt-in email subscriptions and enable_import_lag_alarm = true must plan the email subscription and 48h PromQL ImportLagHigh alarm."
  }
}

run "observability_module_rejects_invalid_email" {
  command = plan

  module {
    source = "./modules/observability"
  }

  variables {
    alarm_notification_emails = ["not-an-email"]
  }

  expect_failures = [var.alarm_notification_emails]
}

run "observability_module_rejects_region_outside_eu_west_1" {
  command = plan

  module {
    source = "./modules/observability"
  }

  variables {
    aws_region = "us-east-1"
  }

  expect_failures = [var.aws_region]
}

run "observability_module_rejects_missing_dlq_queue_name" {
  command = plan

  module {
    source = "./modules/observability"
  }

  variables {
    sqs_queue_names = {
      analysis_requests = "analysis-requests"
      analysis_results  = "analysis-results"
    }
  }

  expect_failures = [var.sqs_queue_names]
}
