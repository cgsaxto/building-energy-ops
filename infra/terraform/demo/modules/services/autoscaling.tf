# Analytics Worker Scale-from-Zero (0 <-> 1) via ECS Application Auto Scaling Step Scaling.
#
# Key AWS CloudWatch & Step Scaling invariants:
# - Capacity: min = 0, max = 1; aws_ecs_service.analytics_worker ignores desired_count changes.
# - Step Scaling uses ExactCapacity with bounds RELATIVE to the alarm threshold:
#     * Scale-out alarm threshold = 1 (>= 1) => metric_interval_lower_bound = "0" covers 1..infinity.
#     * Scale-in  alarm threshold = 0 (<= 0) => metric_interval_upper_bound = "0" covers -infinity..0.
# - Scale-out (0 -> 1): ApproximateNumberOfMessagesVisible >= 1 for 1 minute; missing data is
#   notBreaching so an idle/empty queue stays OK.
# - Scale-in  (1 -> 0): m_visible + m_inflight <= 0 for 15 consecutive minutes; intentionally omits
#   FILL(..., 0) and sets treat_missing_data = "notBreaching" so missing CloudWatch metrics NEVER
#   trigger a false scale-in.
# - These alarms drive scaling actions ONLY (not operational alert emails; see modules/observability).

resource "aws_appautoscaling_target" "analytics_worker" {
  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.main.name}/${aws_ecs_service.analytics_worker.name}"
  min_capacity       = var.worker_min_capacity
  max_capacity       = var.worker_max_capacity
}

resource "aws_appautoscaling_policy" "analytics_worker_scale_out" {
  name               = "${var.name_prefix}-analytics-worker-scale-out"
  policy_type        = "StepScaling"
  resource_id        = aws_appautoscaling_target.analytics_worker.resource_id
  scalable_dimension = aws_appautoscaling_target.analytics_worker.scalable_dimension
  service_namespace  = aws_appautoscaling_target.analytics_worker.service_namespace

  step_scaling_policy_configuration {
    adjustment_type         = "ExactCapacity"
    cooldown                = var.worker_scaling_cooldown_seconds
    metric_aggregation_type = "Maximum"

    step_adjustment {
      metric_interval_lower_bound = "0"
      scaling_adjustment          = var.worker_max_capacity
    }
  }
}

resource "aws_appautoscaling_policy" "analytics_worker_scale_in" {
  name               = "${var.name_prefix}-analytics-worker-scale-in"
  policy_type        = "StepScaling"
  resource_id        = aws_appautoscaling_target.analytics_worker.resource_id
  scalable_dimension = aws_appautoscaling_target.analytics_worker.scalable_dimension
  service_namespace  = aws_appautoscaling_target.analytics_worker.service_namespace

  step_scaling_policy_configuration {
    adjustment_type         = "ExactCapacity"
    cooldown                = var.worker_scaling_cooldown_seconds
    metric_aggregation_type = "Maximum"

    step_adjustment {
      metric_interval_upper_bound = "0"
      scaling_adjustment          = var.worker_min_capacity
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "analytics_worker_scale_out" {
  alarm_name          = "${var.name_prefix}-analytics-worker-scale-out"
  alarm_description   = "Scale analytics-worker from 0 to 1 when ${var.request_queue_name} has >= 1 visible message for ${var.worker_scale_out_evaluation_periods} minute(s)."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = var.worker_scale_out_evaluation_periods
  datapoints_to_alarm = var.worker_scale_out_evaluation_periods
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  treat_missing_data  = "notBreaching"

  dimensions = {
    QueueName = var.request_queue_name
  }

  alarm_actions = [aws_appautoscaling_policy.analytics_worker_scale_out.arn]
}

resource "aws_cloudwatch_metric_alarm" "analytics_worker_scale_in" {
  alarm_name          = "${var.name_prefix}-analytics-worker-scale-in"
  alarm_description   = "Scale analytics-worker from 1 to 0 when visible + in-flight messages on ${var.request_queue_name} stay 0 for ${var.worker_scale_in_evaluation_periods} consecutive minutes; missing data does not scale in."
  comparison_operator = "LessThanOrEqualToThreshold"
  threshold           = 0
  evaluation_periods  = var.worker_scale_in_evaluation_periods
  datapoints_to_alarm = var.worker_scale_in_evaluation_periods
  treat_missing_data  = "notBreaching"

  metric_query {
    id          = "m_visible"
    return_data = false

    metric {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesVisible"
      period      = 60
      stat        = "Maximum"
      dimensions = {
        QueueName = var.request_queue_name
      }
    }
  }

  metric_query {
    id          = "m_inflight"
    return_data = false

    metric {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesNotVisible"
      period      = 60
      stat        = "Maximum"
      dimensions = {
        QueueName = var.request_queue_name
      }
    }
  }

  # Intentionally omits FILL(..., 0): missing CloudWatch datapoints must remain missing so
  # treat_missing_data = "notBreaching" prevents false scale-in during telemetry gaps.
  metric_query {
    id          = "e_total"
    expression  = "m_visible + m_inflight"
    label       = "VisiblePlusInFlightMessages"
    return_data = true
  }

  alarm_actions = [aws_appautoscaling_policy.analytics_worker_scale_in.arn]
}
