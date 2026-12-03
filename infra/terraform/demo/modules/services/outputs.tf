output "ecs_cluster_arn" {
  description = "ARN of the disposable demo ECS cluster."
  value       = aws_ecs_cluster.main.arn
}

output "ecs_cluster_name" {
  description = "Name of the disposable demo ECS cluster."
  value       = aws_ecs_cluster.main.name
}

output "log_group_names" {
  description = "Map of workload name to KMS-encrypted CloudWatch Log Group name."
  value       = { for k, lg in aws_cloudwatch_log_group.service : k => lg.name }
}

output "service_names" {
  description = "Map of the four deployed ECS service names (web, core-api, keycloak, analytics-worker)."
  value = {
    web              = aws_ecs_service.web.name
    core-api         = aws_ecs_service.core_api.name
    keycloak         = aws_ecs_service.keycloak.name
    analytics-worker = aws_ecs_service.analytics_worker.name
  }
}

output "task_definition_arns" {
  description = "Map of all six ECS task definition ARNs (including one-off db-init and demo-runner)."
  value = {
    web              = aws_ecs_task_definition.web.arn
    core-api         = aws_ecs_task_definition.core_api.arn
    keycloak         = aws_ecs_task_definition.keycloak.arn
    analytics-worker = aws_ecs_task_definition.analytics_worker.arn
    db-init          = aws_ecs_task_definition.db_init.arn
    demo-runner      = aws_ecs_task_definition.demo_runner.arn
  }
}

output "worker_scaling_policy_arns" {
  description = "Map of analytics-worker Step Scaling policy ARNs (scale_out, scale_in)."
  value = {
    scale_out = aws_appautoscaling_policy.analytics_worker_scale_out.arn
    scale_in  = aws_appautoscaling_policy.analytics_worker_scale_in.arn
  }
}

output "worker_scaling_alarm_names" {
  description = "Map of CloudWatch alarm names driving analytics-worker scale-from-zero (scale_out, scale_in)."
  value = {
    scale_out = aws_cloudwatch_metric_alarm.analytics_worker_scale_out.alarm_name
    scale_in  = aws_cloudwatch_metric_alarm.analytics_worker_scale_in.alarm_name
  }
}
