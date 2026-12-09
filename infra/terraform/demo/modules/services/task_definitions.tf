# ECS Fargate Task Definitions (4 long-running services + 1 one-off db-init task).
# The analytics HTTP FastAPI service is intentionally NOT deployed: core-api communicates
# exclusively via SQS + S3 with analytics-worker.
#
# Key security & parity invariants:
# - Immutable commit-SHA image tags on all 5 tasks + ARM64 Fargate runtime_platform.
# - Explicit ECS container healthChecks (ECS ignores Dockerfile HEALTHCHECK instructions).
# - Zero plaintext passwords in `environment`; all secrets come from Secrets Manager via `secrets`.
# - Zero local AWS endpoints (no S3Mock/ElasticMQ overrides).
# - core-api binds Actuator 8081 strictly to 127.0.0.1 and exposes no 8081 portMapping.
# - analytics-worker runs `analytics-worker` with zero portMappings (9100/8000 never mapped).
# - Both core-api (ecs) and analytics-worker (json) emit structured JSON logs.
# - RDS connections enforce sslmode=verify-full using the bundled AWS RDS regional CA cert.

locals {
  rds_ca_bundle_path = coalesce(var.rds_ca_bundle_path, "/etc/ssl/certs/aws-rds-${var.aws_region}-bundle.pem")
  ses_smtp_host      = coalesce(var.ses_smtp_host, "email-smtp.${var.aws_region}.amazonaws.com")
  # Use 127.0.0.1 rather than hostname localhost so Java/Python never attempt IPv6 ::1 against
  # ADOT's explicit IPv4 loopback listener (127.0.0.1:4318).
  otlp_traces_endpoint = "http://127.0.0.1:4318/v1/traces"

  # Single source of truth: reuse the exact YAML configs validated against ARM64 ADOT v0.47.0,
  # substituting the target EU region (byte-for-byte identical for eu-west-1; targets eu-south-2 endpoints for Spain).
  core_api_otel_config         = replace(file("${path.module}/../../../../aws/otel/core-api.yaml"), "eu-west-1", var.aws_region)
  analytics_worker_otel_config = replace(file("${path.module}/../../../../aws/otel/analytics-worker.yaml"), "eu-west-1", var.aws_region)

  # Non-routable RFC 6761 .test placeholders keep task definitions structurally valid when
  # domain_name = null (US$0 mock verification) without ever falling back to http://localhost.
  console_origin = var.console_domain_name != null ? "https://${var.console_domain_name}" : "https://console.example.test"
  auth_origin = (
    var.auth_domain_name != null ? "https://${var.auth_domain_name}" :
    var.console_domain_name != null ? "https://${var.console_domain_name}" : "https://auth.example.test"
  )

  core_api_jdbc_url = "jdbc:postgresql://${var.rds_address}:${var.rds_port}/energyops?currentSchema=energyops&sslmode=verify-full&sslrootcert=${local.rds_ca_bundle_path}"
  keycloak_jdbc_url = "jdbc:postgresql://${var.rds_address}:${var.rds_port}/keycloak?sslmode=verify-full&sslrootcert=${local.rds_ca_bundle_path}"

  db_init_master_secrets = var.rds_master_user_secret_arn != null ? [
    {
      name      = "PGUSER"
      valueFrom = "${var.rds_master_user_secret_arn}:username::"
    },
    {
      name      = "PGPASSWORD"
      valueFrom = "${var.rds_master_user_secret_arn}:password::"
    },
  ] : []

  # Non-essential ADOT sidecar definitions:
  # - essential = false: collector crash/stop never stops the task or disrupts core-api / worker.
  # - App container dependsOn condition = "START": collector starts first and stops LAST (giving
  #   stopTimeout = 30s to flush final spans/metrics after the app finishes draining).
  # - portMappings = []: loopback-only 127.0.0.1:4318 & 127.0.0.1:13133 (zero SG ingress).
  core_api_otel_sidecar = var.enable_telemetry_sidecars ? [
    {
      name              = "otel-collector"
      image             = var.adot_collector_image
      essential         = false
      memory            = 192
      memoryReservation = 128
      stopTimeout       = 30
      command           = ["--config=env:AOT_CONFIG_CONTENT"]
      portMappings      = []
      environment = [
        { name = "AWS_REGION", value = var.aws_region },
        { name = "AOT_CONFIG_CONTENT", value = local.core_api_otel_config },
      ]
      healthCheck = {
        command     = ["CMD", "/healthcheck"]
        interval    = 30
        timeout     = 5
        retries     = 3
        startPeriod = 10
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["otel-collector"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "core-api-otel"
        }
      }
    }
  ] : []

  analytics_worker_otel_sidecar = var.enable_telemetry_sidecars ? [
    {
      name              = "otel-collector"
      image             = var.adot_collector_image
      essential         = false
      memory            = 192
      memoryReservation = 128
      stopTimeout       = 30
      command           = ["--config=env:AOT_CONFIG_CONTENT"]
      portMappings      = []
      environment = [
        { name = "AWS_REGION", value = var.aws_region },
        { name = "AOT_CONFIG_CONTENT", value = local.analytics_worker_otel_config },
      ]
      healthCheck = {
        command     = ["CMD", "/healthcheck"]
        interval    = 30
        timeout     = 5
        retries     = 3
        startPeriod = 10
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["otel-collector"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "analytics-worker-otel"
        }
      }
    }
  ] : []
}

# --- 1. web (React SPA + nginx reverse proxy for /api/) ---

resource "aws_ecs_task_definition" "web" {
  family                   = "${var.name_prefix}-web"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "256"
  memory                   = "512"
  execution_role_arn       = var.execution_role_arns["web"]
  task_role_arn            = var.task_role_arns["web"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name      = "web"
      image     = "${var.ecr_repository_urls["web"]}:${var.image_tag}"
      essential = true
      portMappings = [
        {
          containerPort = 80
          hostPort      = 80
          protocol      = "tcp"
        }
      ]
      environment = [
        { name = "CORE_API_URL", value = var.core_api_internal_url },
        { name = "KEYCLOAK_ORIGIN", value = local.auth_origin },
        { name = "NGINX_RESOLVER", value = var.nginx_resolver_ip },
      ]
      healthCheck = {
        command     = ["CMD-SHELL", "wget -q -O /dev/null http://127.0.0.1/healthz || exit 1"]
        interval    = 15
        timeout     = 5
        retries     = 3
        startPeriod = 15
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["web"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "web"
        }
      }
    }
  ])
}

# --- 2. core-api (Spring Boot 4 modular monolith; internal only, 8081 bound to 127.0.0.1) ---

resource "aws_ecs_task_definition" "core_api" {
  family                   = "${var.name_prefix}-core-api"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "512"
  memory                   = "1024"
  execution_role_arn       = var.execution_role_arns["core-api"]
  task_role_arn            = var.task_role_arns["core-api"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode(concat(
    [
      {
        name      = "core-api"
        image     = "${var.ecr_repository_urls["core-api"]}:${var.image_tag}"
        essential = true
        # Cap container memory at 832 MiB (leaving 192 MiB for otel-collector inside the 1024 MiB task)
        # so JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75" never starves the sidecar.
        memory    = var.enable_telemetry_sidecars ? 832 : 1024
        dependsOn = var.enable_telemetry_sidecars ? [{ containerName = "otel-collector", condition = "START" }] : []
        portMappings = [
          {
            containerPort = 8080
            hostPort      = 8080
            protocol      = "tcp"
          }
        ]
        environment = concat(
          [
            { name = "ENVIRONMENT", value = var.environment },
            { name = "AWS_REGION", value = var.aws_region },
            { name = "S3_BUCKET", value = var.app_bucket_name },
            { name = "DB_URL", value = local.core_api_jdbc_url },
            { name = "DB_APP_USER", value = "energyops_app" },
            { name = "DB_OWNER_USER", value = "energyops_owner" },
            { name = "SPRING_FLYWAY_LOCATIONS", value = "classpath:db/migration,classpath:db/demo,classpath:db/demo-aws" },
            { name = "OIDC_ISSUER", value = "${local.auth_origin}/realms/energyops" },
            { name = "OIDC_JWK_SET_URI", value = "${var.keycloak_internal_url}/realms/energyops/protocol/openid-connect/certs" },
            { name = "PUBLIC_URL", value = local.console_origin },
            { name = "SMTP_HOST", value = local.ses_smtp_host },
            { name = "SMTP_PORT", value = tostring(var.ses_smtp_port) },
            { name = "SMTP_AUTH", value = "true" },
            { name = "SMTP_STARTTLS_ENABLE", value = "true" },
            { name = "SMTP_STARTTLS_REQUIRED", value = "true" },
            { name = "NOTIFICATION_FROM", value = var.notification_from_email },
            { name = "LOGGING_STRUCTURED_FORMAT_CONSOLE", value = "ecs" },
            { name = "MANAGEMENT_PORT", value = "8081" },
            { name = "MANAGEMENT_SERVER_ADDRESS", value = "127.0.0.1" },
          ],
          var.enable_telemetry_sidecars ? [
            { name = "MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT", value = local.otlp_traces_endpoint },
          ] : []
        )
        secrets = [
          { name = "DB_OWNER_PASSWORD", valueFrom = var.app_secret_arns["db_owner"] },
          { name = "DB_APP_PASSWORD", valueFrom = var.app_secret_arns["db_app"] },
          { name = "SMTP_USERNAME", valueFrom = "${var.app_secret_arns["ses_smtp"]}:username::" },
          { name = "SMTP_PASSWORD", valueFrom = "${var.app_secret_arns["ses_smtp"]}:password::" },
        ]
        healthCheck = {
          command = [
            "CMD",
            "bash",
            "-c",
            "exec 3<>/dev/tcp/127.0.0.1/8081 && printf 'GET /actuator/health/readiness HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"UP\"' <&3",
          ]
          interval    = 15
          timeout     = 5
          retries     = 5
          startPeriod = 60
        }
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = aws_cloudwatch_log_group.service["core-api"].name
            "awslogs-region"        = var.aws_region
            "awslogs-stream-prefix" = "core-api"
          }
        }
      }
    ],
    local.core_api_otel_sidecar
  ))
}

# --- 3. keycloak (Keycloak 26 production `start --optimized --import-realm` backed by RDS) ---

resource "aws_ecs_task_definition" "keycloak" {
  family                   = "${var.name_prefix}-keycloak"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "512"
  memory                   = "1024"
  execution_role_arn       = var.execution_role_arns["keycloak"]
  task_role_arn            = var.task_role_arns["keycloak"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name      = "keycloak"
      image     = "${var.ecr_repository_urls["keycloak"]}:${var.image_tag}"
      essential = true
      command   = ["start", "--optimized", "--import-realm"]
      portMappings = [
        {
          containerPort = 8080
          hostPort      = 8080
          protocol      = "tcp"
        },
        {
          containerPort = 9000
          hostPort      = 9000
          protocol      = "tcp"
        },
      ]
      environment = [
        { name = "KC_DB", value = "postgres" },
        { name = "KC_DB_URL", value = local.keycloak_jdbc_url },
        { name = "KC_DB_USERNAME", value = "keycloak" },
        { name = "KC_HOSTNAME", value = local.auth_origin },
        { name = "KC_HOSTNAME_BACKCHANNEL_DYNAMIC", value = "true" },
        { name = "KC_PROXY_HEADERS", value = "xforwarded" },
        { name = "KC_HTTP_ENABLED", value = "true" },
        { name = "KC_HEALTH_ENABLED", value = "true" },
        { name = "KC_BOOTSTRAP_ADMIN_USERNAME", value = "admin" },
        { name = "CONSOLE_ORIGIN", value = local.console_origin },
        { name = "JAVA_OPTS_APPEND", value = "-Dkeycloak.migration.replace-placeholders=true" },
      ]
      secrets = [
        { name = "KC_DB_PASSWORD", valueFrom = var.app_secret_arns["db_keycloak"] },
        { name = "KC_BOOTSTRAP_ADMIN_PASSWORD", valueFrom = var.app_secret_arns["keycloak_admin"] },
        { name = "METER_INGESTION_CLIENT_SECRET", valueFrom = "${var.app_secret_arns["keycloak_clients"]}:METER_INGESTION_CLIENT_SECRET::" },
        { name = "DEMO_RUNNER_CLIENT_SECRET", valueFrom = "${var.app_secret_arns["keycloak_clients"]}:DEMO_RUNNER_CLIENT_SECRET::" },
      ]
      healthCheck = {
        command = [
          "CMD",
          "bash",
          "-c",
          "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"UP\"' <&3",
        ]
        interval    = 30
        timeout     = 5
        retries     = 5
        startPeriod = 90
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["keycloak"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "keycloak"
        }
      }
    }
  ])
}

# --- 4. analytics-worker (SQS consumer only; no HTTP server, zero portMappings) ---

resource "aws_ecs_task_definition" "analytics_worker" {
  family                   = "${var.name_prefix}-analytics-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "512"
  memory                   = "1024"
  execution_role_arn       = var.execution_role_arns["analytics-worker"]
  task_role_arn            = var.task_role_arns["analytics-worker"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode(concat(
    [
      {
        name      = "analytics-worker"
        image     = "${var.ecr_repository_urls["analytics"]}:${var.image_tag}"
        essential = true
        memory    = var.enable_telemetry_sidecars ? 832 : 1024
        dependsOn = var.enable_telemetry_sidecars ? [{ containerName = "otel-collector", condition = "START" }] : []
        command   = ["analytics-worker"]
        # Fargate maximum graceful shutdown window: worker catches SIGTERM, finishes its in-flight
        # job before exiting; if killed after 120 s, SQS redelivers after visibility_timeout (900 s).
        stopTimeout  = 120
        portMappings = []
        environment = concat(
          [
            { name = "ENVIRONMENT", value = var.environment },
            { name = "AWS_REGION", value = var.aws_region },
            { name = "ANALYTICS_BUCKET", value = var.app_bucket_name },
            { name = "ANALYTICS_LOG_FORMAT", value = "json" },
          ],
          var.enable_telemetry_sidecars ? [
            { name = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", value = local.otlp_traces_endpoint },
          ] : []
        )
        healthCheck = {
          command = [
            "CMD",
            "python",
            "-c",
            "import os,sys,time; sys.exit(0 if time.time() - os.path.getmtime('/tmp/analytics-worker.alive') < 60 else 1)",
          ]
          interval    = 15
          timeout     = 5
          retries     = 3
          startPeriod = 30
        }
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = aws_cloudwatch_log_group.service["analytics-worker"].name
            "awslogs-region"        = var.aws_region
            "awslogs-stream-prefix" = "analytics-worker"
          }
        }
      }
    ],
    local.analytics_worker_otel_sidecar
  ))
}

# --- 5. db-init (One-off RDS role & database bootstrap task; no ECS service) ---

resource "aws_ecs_task_definition" "db_init" {
  family                   = "${var.name_prefix}-db-init"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "256"
  memory                   = "512"
  execution_role_arn       = var.execution_role_arns["db-init"]
  task_role_arn            = var.task_role_arns["db-init"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name         = "db-init"
      image        = "${var.ecr_repository_urls["db-init"]}:${var.image_tag}"
      essential    = true
      portMappings = []
      environment = [
        { name = "PGHOST", value = var.rds_address },
        { name = "PGPORT", value = tostring(var.rds_port) },
        { name = "PGDATABASE", value = "energyops" },
        { name = "PGSSLMODE", value = "verify-full" },
        { name = "PGSSLROOTCERT", value = local.rds_ca_bundle_path },
      ]
      secrets = concat(
        local.db_init_master_secrets,
        [
          { name = "ENERGYOPS_OWNER_PASSWORD", valueFrom = var.app_secret_arns["db_owner"] },
          { name = "ENERGYOPS_APP_PASSWORD", valueFrom = var.app_secret_arns["db_app"] },
          { name = "KEYCLOAK_DB_PASSWORD", valueFrom = var.app_secret_arns["db_keycloak"] },
        ]
      )
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["db-init"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "db-init"
        }
      }
    }
  ])
}

# --- 6. demo-runner (one-off VPC-internal Fargate task for weather import & demo replay) ---
# Calls core-api directly via Cloud Map (`http://core-api.energyops.internal:8080`) to bypass
# ALB and nginx 60 s defaults on long Met Éireann weather imports, while authenticating against
# the public auth origin so JWT `iss` matches core-api's OIDC_ISSUER even with dynamic backchannel.

resource "aws_ecs_task_definition" "demo_runner" {
  family                   = "${var.name_prefix}-demo-runner"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "256"
  memory                   = "512"
  execution_role_arn       = var.execution_role_arns["demo-runner"]
  task_role_arn            = var.task_role_arns["demo-runner"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.fargate_cpu_architecture
  }

  container_definitions = jsonencode([
    {
      name         = "demo-runner"
      image        = "${var.ecr_repository_urls["demo-runner"]}:${var.image_tag}"
      essential    = true
      portMappings = []
      environment = [
        { name = "API_URL", value = var.core_api_internal_url },
        { name = "KEYCLOAK_URL", value = local.auth_origin },
        { name = "KEYCLOAK_REALM", value = "energyops" },
        { name = "INGESTION_CLIENT_ID", value = "meter-ingestion" },
        { name = "DEMO_CLIENT_ID", value = "demo-runner" },
      ]
      secrets = [
        { name = "INGESTION_CLIENT_SECRET", valueFrom = "${var.app_secret_arns["keycloak_clients"]}:METER_INGESTION_CLIENT_SECRET::" },
        { name = "DEMO_CLIENT_SECRET", valueFrom = "${var.app_secret_arns["keycloak_clients"]}:DEMO_RUNNER_CLIENT_SECRET::" },
      ]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.service["demo-runner"].name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "demo-runner"
        }
      }
    }
  ])
}
