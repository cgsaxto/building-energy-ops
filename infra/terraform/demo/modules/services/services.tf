# Four ECS Fargate Services (web, core-api, keycloak, analytics-worker).
# - No ECS service for db-init (executed on demand via `aws ecs run-task`).
# - No ECS service for the analytics FastAPI HTTP server (core-api never calls it).
# - Per ADR-0026, tasks run in public subnets with assign_public_ip = true and strict zero-public-ingress SGs.

resource "aws_ecs_service" "web" {
  name                              = "${var.name_prefix}-web"
  cluster                           = aws_ecs_cluster.main.id
  task_definition                   = aws_ecs_task_definition.web.arn
  desired_count                     = var.service_desired_counts.web
  launch_type                       = "FARGATE"
  health_check_grace_period_seconds = 30
  enable_execute_command            = var.enable_execute_command

  network_configuration {
    subnets          = var.public_subnet_ids
    security_groups  = [var.security_group_ids["web"]]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = var.target_group_arns["web"]
    container_name   = "web"
    container_port   = 80
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
}

resource "aws_ecs_service" "core_api" {
  name                   = "${var.name_prefix}-core-api"
  cluster                = aws_ecs_cluster.main.id
  task_definition        = aws_ecs_task_definition.core_api.arn
  desired_count          = var.service_desired_counts.core_api
  launch_type            = "FARGATE"
  enable_execute_command = var.enable_execute_command

  network_configuration {
    subnets          = var.public_subnet_ids
    security_groups  = [var.security_group_ids["core-api"]]
    assign_public_ip = true
  }

  # Internal only (NOT mounted on ALB): web resolves core-api via Cloud Map private DNS A record.
  service_registries {
    registry_arn = var.cloudmap_service_arns["core-api"]
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
}

resource "aws_ecs_service" "keycloak" {
  name                              = "${var.name_prefix}-keycloak"
  cluster                           = aws_ecs_cluster.main.id
  task_definition                   = aws_ecs_task_definition.keycloak.arn
  desired_count                     = var.service_desired_counts.keycloak
  launch_type                       = "FARGATE"
  health_check_grace_period_seconds = 120
  enable_execute_command            = var.enable_execute_command

  network_configuration {
    subnets          = var.public_subnet_ids
    security_groups  = [var.security_group_ids["keycloak"]]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = var.target_group_arns["keycloak"]
    container_name   = "keycloak"
    container_port   = 8080
  }

  # Also registered in Cloud Map so core-api fetches JWKS directly over internal DNS without ALB hairpinning.
  service_registries {
    registry_arn = var.cloudmap_service_arns["keycloak"]
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
}

resource "aws_ecs_service" "analytics_worker" {
  name                   = "${var.name_prefix}-analytics-worker"
  cluster                = aws_ecs_cluster.main.id
  task_definition        = aws_ecs_task_definition.analytics_worker.arn
  desired_count          = var.service_desired_counts.analytics_worker
  launch_type            = "FARGATE"
  enable_execute_command = var.enable_execute_command

  network_configuration {
    subnets          = var.public_subnet_ids
    security_groups  = [var.security_group_ids["analytics-worker"]]
    assign_public_ip = true
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  # Application Auto Scaling (Step 5) adjusts desired_count dynamically between 0 and 1.
  lifecycle {
    ignore_changes = [desired_count]
  }
}
