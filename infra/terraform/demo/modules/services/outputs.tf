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
  description = "Map of all five ECS task definition ARNs (including one-off db-init)."
  value = {
    web              = aws_ecs_task_definition.web.arn
    core-api         = aws_ecs_task_definition.core_api.arn
    keycloak         = aws_ecs_task_definition.keycloak.arn
    analytics-worker = aws_ecs_task_definition.analytics_worker.arn
    db-init          = aws_ecs_task_definition.db_init.arn
  }
}
