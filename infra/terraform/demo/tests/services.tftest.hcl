mock_provider "aws" {
  mock_resource "aws_ecs_cluster" {
    defaults = {
      arn = "arn:aws:ecs:eu-west-1:123456789012:cluster/energyops-demo-cluster"
    }
  }

  mock_resource "aws_ecs_task_definition" {
    defaults = {
      arn = "arn:aws:ecs:eu-west-1:123456789012:task-definition/energyops-demo-mock:1"
    }
  }

  mock_resource "aws_appautoscaling_policy" {
    defaults = {
      arn = "arn:aws:autoscaling:eu-west-1:123456789012:scalingPolicy:0192a000-0000-7000-8000-000000000001:resource/ecs/service/energyops-demo-cluster/energyops-demo-analytics-worker:policyName/mock"
    }
  }
}

variables {
  name_prefix = "energyops-demo"
  kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
  ecr_repository_urls = {
    core-api    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/core-api"
    analytics   = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/analytics"
    web         = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/web"
    keycloak    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/keycloak"
    db-init     = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/db-init"
    demo-runner = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/demo-runner"
  }
  image_tag         = "93aea5c"
  public_subnet_ids = ["subnet-pub-1", "subnet-pub-2"]
  security_group_ids = {
    web              = "sg-web"
    core-api         = "sg-core-api"
    keycloak         = "sg-keycloak"
    analytics-worker = "sg-analytics-worker"
    db-init          = "sg-db-init"
    demo-runner      = "sg-demo-runner"
  }
  target_group_arns = {
    web      = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:targetgroup/energyops-demo-web/1111111111111111"
    keycloak = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:targetgroup/energyops-demo-keycloak/2222222222222222"
  }
  cloudmap_service_arns = {
    core-api = "arn:aws:servicediscovery:eu-west-1:123456789012:service/srv-core-api"
    keycloak = "arn:aws:servicediscovery:eu-west-1:123456789012:service/srv-keycloak"
  }
  core_api_internal_url      = "http://core-api.energyops.internal:8080"
  keycloak_internal_url      = "http://keycloak.energyops.internal:8080"
  console_domain_name        = "console.example.test"
  auth_domain_name           = "auth.example.test"
  app_bucket_name            = "energyops-demo-data-123456789012-eu-west-1"
  rds_address                = "energyops-demo-postgres.abcdefghijkl.eu-west-1.rds.amazonaws.com"
  rds_master_user_secret_arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
  app_secret_arns = {
    db_owner         = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-owner-AAAAAA"
    db_app           = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-app-BBBBBB"
    db_keycloak      = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/keycloak-CCCCCC"
    keycloak_admin   = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/bootstrap-admin-DDDDDD"
    keycloak_clients = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/client-secrets-EEEEEE"
    ses_smtp         = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/ses/smtp-credentials-FFFFFF"
  }
  task_role_arns = {
    web              = "arn:aws:iam::123456789012:role/energyops-demo-web-task"
    core-api         = "arn:aws:iam::123456789012:role/energyops-demo-core-api-task"
    keycloak         = "arn:aws:iam::123456789012:role/energyops-demo-keycloak-task"
    analytics-worker = "arn:aws:iam::123456789012:role/energyops-demo-analytics-worker-task"
    db-init          = "arn:aws:iam::123456789012:role/energyops-demo-db-init-task"
    demo-runner      = "arn:aws:iam::123456789012:role/energyops-demo-demo-runner-task"
  }
  execution_role_arns = {
    web              = "arn:aws:iam::123456789012:role/energyops-demo-web-exec"
    core-api         = "arn:aws:iam::123456789012:role/energyops-demo-core-api-exec"
    keycloak         = "arn:aws:iam::123456789012:role/energyops-demo-keycloak-exec"
    analytics-worker = "arn:aws:iam::123456789012:role/energyops-demo-analytics-worker-exec"
    db-init          = "arn:aws:iam::123456789012:role/energyops-demo-db-init-exec"
    demo-runner      = "arn:aws:iam::123456789012:role/energyops-demo-demo-runner-exec"
  }
  notification_from_email = "ops@console.example.test"
}

run "services_module_enforces_step4_invariants_and_destroys_cleanly" {
  command = apply

  module {
    source = "./modules/services"
  }

  # 1. All 7 KMS-encrypted CloudWatch Log Groups live under /energyops/demo/* with 7-14 day retention
  assert {
    condition = (
      length(aws_cloudwatch_log_group.service) == 7 &&
      contains(keys(aws_cloudwatch_log_group.service), "otel-collector") &&
      contains(keys(aws_cloudwatch_log_group.service), "demo-runner") &&
      alltrue([for lg in aws_cloudwatch_log_group.service : startswith(lg.name, "/energyops/demo/") && lg.kms_key_id == var.kms_key_arn && lg.retention_in_days >= 7 && lg.retention_in_days <= 14])
    )
    error_message = "All 7 CloudWatch Log Groups (incl. otel-collector and demo-runner) must live under /energyops/demo/* with shared KMS encryption and 7-14 day retention."
  }

  # 2. All 6 task definitions run Fargate LINUX/ARM64 with immutable commit-SHA tags
  assert {
    condition = alltrue([
      for td in [
        aws_ecs_task_definition.web,
        aws_ecs_task_definition.core_api,
        aws_ecs_task_definition.keycloak,
        aws_ecs_task_definition.analytics_worker,
        aws_ecs_task_definition.db_init,
        aws_ecs_task_definition.demo_runner,
        ] : (
        td.runtime_platform[0].operating_system_family == "LINUX" &&
        td.runtime_platform[0].cpu_architecture == "ARM64" &&
        endswith(jsondecode(td.container_definitions)[0].image, ":93aea5c")
      )
    ])
    error_message = "All 6 task definitions must target Fargate LINUX/ARM64 with immutable commit-SHA image tag."
  }

  # 3. core-api + ADOT sidecar: OIDC public/internal split, demo-aws Flyway, SES STARTTLS, ECS JSON logs,
  #    MANAGEMENT_SERVER_ADDRESS=127.0.0.1, no 8081/4318 portMappings, 832+192 MiB split, essential=false sidecar, dependsOn START
  assert {
    condition = (
      length(jsondecode(aws_ecs_task_definition.core_api.container_definitions)) == 2 &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].memory == 832 &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].dependsOn == [{ containerName = "otel-collector", condition = "START" }] &&
      length(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].portMappings) == 1 &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].portMappings[0].containerPort == 8080 &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "OIDC_ISSUER", value = "https://auth.example.test/realms/energyops" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "OIDC_JWK_SET_URI", value = "http://keycloak.energyops.internal:8080/realms/energyops/protocol/openid-connect/certs" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "SPRING_FLYWAY_LOCATIONS", value = "classpath:db/migration,classpath:db/demo,classpath:db/demo-aws" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "S3_BUCKET", value = var.app_bucket_name }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "PUBLIC_URL", value = "https://console.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "SMTP_AUTH", value = "true" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "SMTP_STARTTLS_ENABLE", value = "true" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "SMTP_STARTTLS_REQUIRED", value = "true" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "NOTIFICATION_FROM", value = "ops@console.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "LOGGING_STRUCTURED_FORMAT_CONSOLE", value = "ecs" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "MANAGEMENT_SERVER_ADDRESS", value = "127.0.0.1" }) &&
      contains(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].environment, { name = "MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT", value = "http://127.0.0.1:4318/v1/traces" }) &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].name == "otel-collector" &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].essential == false &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].memory == 192 &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].stopTimeout == 30 &&
      length(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].portMappings) == 0 &&
      endswith(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].image, ":v0.47.0") &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[1].healthCheck.command == ["CMD", "/healthcheck"] &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "127.0.0.1:8081") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "monitoring.eu-west-1.amazonaws.com/v1/metrics") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "xray.eu-west-1.amazonaws.com/v1/traces") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "sslmode=verify-full") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "aws-rds-eu-west-1-bundle.pem") &&
      !strcontains(aws_ecs_task_definition.core_api.container_definitions, "SPRING_CLOUD_AWS_S3_ENDPOINT") &&
      !strcontains(aws_ecs_task_definition.core_api.container_definitions, "SPRING_CLOUD_AWS_SQS_ENDPOINT") &&
      !strcontains(aws_ecs_task_definition.core_api.container_definitions, "http://localhost") &&
      length(jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].secrets) == 4 &&
      jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].healthCheck.command[0] == "CMD" &&
      strcontains(join(" ", jsondecode(aws_ecs_task_definition.core_api.container_definitions)[0].healthCheck.command), "/actuator/health/readiness") &&
      length(aws_ecs_service.core_api.load_balancer) == 0 &&
      length(aws_ecs_service.core_api.service_registries) == 1
    )
    error_message = "core-api task/service must enforce internal-only Cloud Map registration, loopback 8081, non-essential ADOT sidecar (832+192 MiB, dependsOn START, zero portMappings), verify-full TLS, SES STARTTLS, ECS JSON logs, demo-aws Flyway, and ECS healthCheck."
  }

  # 4. web: Cloud Map CORE_API_URL, AWS KEYCLOAK_ORIGIN, NGINX_RESOLVER, ALB TG 80, ECS healthCheck
  assert {
    condition = (
      contains(jsondecode(aws_ecs_task_definition.web.container_definitions)[0].environment, { name = "CORE_API_URL", value = "http://core-api.energyops.internal:8080" }) &&
      contains(jsondecode(aws_ecs_task_definition.web.container_definitions)[0].environment, { name = "KEYCLOAK_ORIGIN", value = "https://auth.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.web.container_definitions)[0].environment, { name = "NGINX_RESOLVER", value = "169.254.169.253" }) &&
      strcontains(join(" ", jsondecode(aws_ecs_task_definition.web.container_definitions)[0].healthCheck.command), "http://127.0.0.1/healthz") &&
      length(aws_ecs_service.web.load_balancer) == 1 &&
      aws_ecs_service.web.network_configuration[0].assign_public_ip == true
    )
    error_message = "web task/service must point CORE_API_URL at Cloud Map FQDN, set KEYCLOAK_ORIGIN, define ECS healthCheck, and attach to ALB web target group."
  }

  # 5. keycloak: start --optimized --import-realm (never start-dev), RDS verify-full, xforwarded, healthCheck on 9000, Secrets Manager injection
  assert {
    condition = (
      jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].command == ["start", "--optimized", "--import-realm"] &&
      !strcontains(aws_ecs_task_definition.keycloak.container_definitions, "start-dev") &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "KC_DB", value = "postgres" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "KC_HOSTNAME", value = "https://auth.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "KC_PROXY_HEADERS", value = "xforwarded" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "KC_HTTP_ENABLED", value = "true" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "KC_HEALTH_ENABLED", value = "true" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "CONSOLE_ORIGIN", value = "https://console.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].environment, { name = "JAVA_OPTS_APPEND", value = "-Dkeycloak.migration.replace-placeholders=true" }) &&
      strcontains(aws_ecs_task_definition.keycloak.container_definitions, "sslmode=verify-full") &&
      length(jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].secrets) == 4 &&
      jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].healthCheck.command[0] == "CMD" &&
      strcontains(join(" ", jsondecode(aws_ecs_task_definition.keycloak.container_definitions)[0].healthCheck.command), "/health/ready") &&
      length(aws_ecs_service.keycloak.load_balancer) == 1 &&
      length(aws_ecs_service.keycloak.service_registries) == 1
    )
    error_message = "Keycloak must run start --optimized --import-realm with PostgreSQL verify-full TLS, xforwarded headers, Secrets Manager injection, ALB + Cloud Map registration, and ECS healthCheck."
  }

  # 6. analytics-worker + ADOT sidecar: worker command only, stopTimeout=120, 832+192 MiB split, zero portMappings, JSON logs, ENVIRONMENT=demo, OTLP endpoint, essential=false sidecar, starts at desired_count = 0
  assert {
    condition = (
      length(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)) == 2 &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].memory == 832 &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].dependsOn == [{ containerName = "otel-collector", condition = "START" }] &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].command == ["analytics-worker"] &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].stopTimeout == 120 &&
      length(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].portMappings) == 0 &&
      contains(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].environment, { name = "ENVIRONMENT", value = "demo" }) &&
      contains(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].environment, { name = "ANALYTICS_BUCKET", value = var.app_bucket_name }) &&
      contains(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].environment, { name = "ANALYTICS_LOG_FORMAT", value = "json" }) &&
      contains(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].environment, { name = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", value = "http://127.0.0.1:4318/v1/traces" }) &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[1].name == "otel-collector" &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[1].essential == false &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[1].memory == 192 &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[1].stopTimeout == 30 &&
      length(jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[1].portMappings) == 0 &&
      strcontains(aws_ecs_task_definition.analytics_worker.container_definitions, "127.0.0.1:9100") &&
      !strcontains(aws_ecs_task_definition.analytics_worker.container_definitions, "AWS_ENDPOINT_URL_") &&
      jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].healthCheck.command[0] == "CMD" &&
      strcontains(join(" ", jsondecode(aws_ecs_task_definition.analytics_worker.container_definitions)[0].healthCheck.command), "/tmp/analytics-worker.alive") &&
      aws_ecs_service.analytics_worker.desired_count == 0 &&
      length(aws_ecs_service.analytics_worker.load_balancer) == 0
    )
    error_message = "analytics-worker must run worker-only with stopTimeout=120, non-essential ADOT sidecar (832+192 MiB, dependsOn START, zero portMappings), ENVIRONMENT=demo, ANALYTICS_BUCKET, JSON logs, OTLP traces endpoint, heartbeat healthCheck, no local endpoints, and desired_count = 0."
  }

  # 6b. Step 5 Worker Step Scaling (0 <-> 1 ExactCapacity, 0->1 visible>=1 for 1m notBreaching,
  #     1->0 visible+in-flight<=0 for 15m without FILL and notBreaching)
  assert {
    condition = (
      aws_appautoscaling_target.analytics_worker.service_namespace == "ecs" &&
      aws_appautoscaling_target.analytics_worker.scalable_dimension == "ecs:service:DesiredCount" &&
      aws_appautoscaling_target.analytics_worker.min_capacity == 0 &&
      aws_appautoscaling_target.analytics_worker.max_capacity == 1 &&
      aws_appautoscaling_policy.analytics_worker_scale_out.policy_type == "StepScaling" &&
      aws_appautoscaling_policy.analytics_worker_scale_out.step_scaling_policy_configuration[0].adjustment_type == "ExactCapacity" &&
      aws_appautoscaling_policy.analytics_worker_scale_out.step_scaling_policy_configuration[0].metric_aggregation_type == "Maximum" &&
      one(aws_appautoscaling_policy.analytics_worker_scale_out.step_scaling_policy_configuration[0].step_adjustment).metric_interval_lower_bound == "0" &&
      one(aws_appautoscaling_policy.analytics_worker_scale_out.step_scaling_policy_configuration[0].step_adjustment).scaling_adjustment == 1 &&
      aws_appautoscaling_policy.analytics_worker_scale_in.policy_type == "StepScaling" &&
      aws_appautoscaling_policy.analytics_worker_scale_in.step_scaling_policy_configuration[0].adjustment_type == "ExactCapacity" &&
      aws_appautoscaling_policy.analytics_worker_scale_in.step_scaling_policy_configuration[0].metric_aggregation_type == "Maximum" &&
      one(aws_appautoscaling_policy.analytics_worker_scale_in.step_scaling_policy_configuration[0].step_adjustment).metric_interval_upper_bound == "0" &&
      one(aws_appautoscaling_policy.analytics_worker_scale_in.step_scaling_policy_configuration[0].step_adjustment).scaling_adjustment == 0
    )
    error_message = "Worker autoscaling must configure min=0, max=1, StepScaling ExactCapacity with relative step bounds 0->1 and 1->0."
  }

  assert {
    condition = (
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.namespace == "AWS/SQS" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.metric_name == "ApproximateNumberOfMessagesVisible" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.dimensions["QueueName"] == "analysis-requests" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.statistic == "Maximum" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.period == 60 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.evaluation_periods == 1 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.datapoints_to_alarm == 1 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.comparison_operator == "GreaterThanOrEqualToThreshold" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.threshold == 1 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_out.treat_missing_data == "notBreaching" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_in.comparison_operator == "LessThanOrEqualToThreshold" &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_in.threshold == 0 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_in.evaluation_periods == 15 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_in.datapoints_to_alarm == 15 &&
      aws_cloudwatch_metric_alarm.analytics_worker_scale_in.treat_missing_data == "notBreaching" &&
      length(aws_cloudwatch_metric_alarm.analytics_worker_scale_in.metric_query) == 3 &&
      one([for q in aws_cloudwatch_metric_alarm.analytics_worker_scale_in.metric_query : q.expression if q.id == "e_total"]) == "m_visible + m_inflight" &&
      !strcontains(one([for q in aws_cloudwatch_metric_alarm.analytics_worker_scale_in.metric_query : q.expression if q.id == "e_total"]), "FILL") &&
      one([for q in aws_cloudwatch_metric_alarm.analytics_worker_scale_in.metric_query : q.metric[0].metric_name if q.id == "m_visible"]) == "ApproximateNumberOfMessagesVisible" &&
      one([for q in aws_cloudwatch_metric_alarm.analytics_worker_scale_in.metric_query : q.metric[0].metric_name if q.id == "m_inflight"]) == "ApproximateNumberOfMessagesNotVisible"
    )
    error_message = "Worker scaling alarms must enforce 0->1 (visible>=1 for 1m, notBreaching) and 1->0 (m_visible + m_inflight <= 0 for 15m without FILL, notBreaching)."
  }

  # 7. db-init & demo-runner one-off tasks: zero portMappings, zero ECS services, proper secret/URL wiring, zero ECS Exec SSM policy by default
  assert {
    condition = (
      length(jsondecode(aws_ecs_task_definition.db_init.container_definitions)[0].portMappings) == 0 &&
      contains(jsondecode(aws_ecs_task_definition.db_init.container_definitions)[0].environment, { name = "PGSSLMODE", value = "verify-full" }) &&
      contains(jsondecode(aws_ecs_task_definition.db_init.container_definitions)[0].environment, { name = "PGSSLROOTCERT", value = "/etc/ssl/certs/aws-rds-eu-west-1-bundle.pem" }) &&
      length(jsondecode(aws_ecs_task_definition.db_init.container_definitions)[0].secrets) == 5 &&
      length(jsondecode(aws_ecs_task_definition.demo_runner.container_definitions)[0].portMappings) == 0 &&
      contains(jsondecode(aws_ecs_task_definition.demo_runner.container_definitions)[0].environment, { name = "API_URL", value = "http://core-api.energyops.internal:8080" }) &&
      contains(jsondecode(aws_ecs_task_definition.demo_runner.container_definitions)[0].environment, { name = "KEYCLOAK_URL", value = "https://auth.example.test" }) &&
      contains(jsondecode(aws_ecs_task_definition.demo_runner.container_definitions)[0].environment, { name = "DEMO_CLIENT_ID", value = "demo-runner" }) &&
      length(jsondecode(aws_ecs_task_definition.demo_runner.container_definitions)[0].secrets) == 2 &&
      !strcontains(aws_ecs_task_definition.demo_runner.container_definitions, "DEMO_PASSWORD") &&
      length(aws_iam_role_policy.ecs_exec_ssm) == 0 &&
      length(output.service_names) == 4 &&
      length(output.task_definition_arns) == 6
    )
    error_message = "db-init and demo-runner must be one-off task definitions only (4 ECS services, 6 task definitions) with VPC-internal core-api URL, public auth URL, Secrets Manager client secrets, and no hardcoded DEMO_PASSWORD."
  }
}

run "services_module_attaches_ssm_policy_only_when_ecs_exec_enabled" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    enable_execute_command = true
  }

  assert {
    condition = (
      length(aws_iam_role_policy.ecs_exec_ssm) == 4 &&
      aws_ecs_service.web.enable_execute_command == true &&
      aws_ecs_service.keycloak.enable_execute_command == true
    )
    error_message = "Enabling enable_execute_command must attach scoped SSM Messages policies to the 4 service task roles."
  }
}

run "services_module_rejects_mutable_latest_image_tag" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    image_tag = "latest"
  }

  expect_failures = [var.image_tag]
}

run "services_module_rejects_non_tls_ses_port" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    ses_smtp_port = 25
  }

  expect_failures = [var.ses_smtp_port]
}

run "services_module_rejects_invalid_architecture" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    fargate_cpu_architecture = "MIPS"
  }

  expect_failures = [var.fargate_cpu_architecture]
}

run "services_module_rejects_nonzero_worker_min_capacity" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    worker_min_capacity = 1
  }

  expect_failures = [var.worker_min_capacity]
}

run "services_module_adapts_ses_rds_ca_and_adot_endpoints_for_eu_south_2" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    aws_region  = "eu-south-2"
    kms_key_arn = "arn:aws:kms:eu-south-2:123456789012:key/0192a000-0000-7000-8000-000000000099"
    ecr_repository_urls = {
      core-api    = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/core-api"
      analytics   = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/analytics"
      web         = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/web"
      keycloak    = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/keycloak"
      db-init     = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/db-init"
      demo-runner = "123456789012.dkr.ecr.eu-south-2.amazonaws.com/energyops/demo-runner"
    }
    target_group_arns = {
      web      = "arn:aws:elasticloadbalancing:eu-south-2:123456789012:targetgroup/energyops-demo-web/1111111111111111"
      keycloak = "arn:aws:elasticloadbalancing:eu-south-2:123456789012:targetgroup/energyops-demo-keycloak/2222222222222222"
    }
    cloudmap_service_arns = {
      core-api = "arn:aws:servicediscovery:eu-south-2:123456789012:service/srv-core-api"
      keycloak = "arn:aws:servicediscovery:eu-south-2:123456789012:service/srv-keycloak"
    }
    app_bucket_name            = "energyops-demo-data-123456789012-eu-south-2"
    rds_address                = "energyops-demo-postgres.abcdefghijkl.eu-south-2.rds.amazonaws.com"
    rds_master_user_secret_arn = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
    app_secret_arns = {
      db_owner         = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/db/energyops-owner-AAAAAA"
      db_app           = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/db/energyops-app-BBBBBB"
      db_keycloak      = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/db/keycloak-CCCCCC"
      keycloak_admin   = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/keycloak/bootstrap-admin-DDDDDD"
      keycloak_clients = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/keycloak/client-secrets-EEEEEE"
      ses_smtp         = "arn:aws:secretsmanager:eu-south-2:123456789012:secret:energyops-demo/ses/smtp-credentials-FFFFFF"
    }
  }

  assert {
    condition = (
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "email-smtp.eu-south-2.amazonaws.com") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "aws-rds-eu-south-2-bundle.pem") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "monitoring.eu-south-2.amazonaws.com") &&
      strcontains(aws_ecs_task_definition.core_api.container_definitions, "xray.eu-south-2.amazonaws.com") &&
      !strcontains(aws_ecs_task_definition.core_api.container_definitions, "eu-west-1") &&
      strcontains(aws_ecs_task_definition.analytics_worker.container_definitions, "monitoring.eu-south-2.amazonaws.com") &&
      !strcontains(aws_ecs_task_definition.analytics_worker.container_definitions, "eu-west-1")
    )
    error_message = "Services module in eu-south-2 must route SES SMTP, RDS CA bundle path, and ADOT OTLP endpoints to eu-south-2 with zero eu-west-1 leakage."
  }
}

run "services_module_rejects_cross_region_kms_key_arn" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    aws_region  = "eu-south-2"
    kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
  }

  expect_failures = [var.kms_key_arn]
}

run "services_module_rejects_mutable_latest_adot_image" {
  command = plan

  module {
    source = "./modules/services"
  }

  variables {
    adot_collector_image = "public.ecr.aws/aws-observability/aws-otel-collector:latest"
  }

  expect_failures = [var.adot_collector_image]
}
