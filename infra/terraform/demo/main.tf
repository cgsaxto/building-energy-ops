# Disposable zero-cost AWS Resource Group indexing every resource tagged with this demo
# stack. Useful for verifying zero leftover billable resources after `terraform destroy`,
# and intentionally has NO prevent_destroy lifecycle block.
#
# ADR-0011 / ADR-0026 module layout wired into this root:
#   - modules/network       (Step 2: VPC, 2+2 subnets, S3 Gateway Endpoint, Cloud Map, SGs, ALB)
#   - modules/data          (Step 3/6: RDS PG17, S3, 4x SQS, 6 Secrets, Task/Exec IAM incl. OTLP)
#   - modules/services      (Step 4-6: ECS Fargate ARM64, ADOT sidecars, worker 0<->1 Step Scaling)
#   - modules/observability (Step 5-6: KMS SNS, SQS Age/DLQ + NFR-05 PromQL CloudWatch alarms)
resource "aws_resourcegroups_group" "demo" {
  name        = "${var.project_name}-${var.environment}"
  description = "Disposable ${var.environment} stack resources for ${var.project_name} (safe to destroy without affecting persistent shared resources)."

  resource_query {
    type = "TAG_FILTERS_1_0"
    query = jsonencode({
      ResourceTypeFilters = ["AWS::AllSupported"]
      TagFilters = [
        {
          Key    = "Project"
          Values = [var.project_name]
        },
        {
          Key    = "Stack"
          Values = ["demo"]
        },
        {
          Key    = "Environment"
          Values = [var.environment]
        },
        {
          Key    = "Disposable"
          Values = ["true"]
        }
      ]
    })
  }
}

module "network" {
  source = "./modules/network"

  name_prefix         = "${var.project_name}-${var.environment}"
  aws_region          = var.aws_region
  vpc_cidr            = var.vpc_cidr
  availability_zones  = var.availability_zones
  alb_ingress_cidrs   = var.alb_ingress_cidrs
  cloudmap_namespace  = var.cloudmap_namespace
  console_domain_name = local.console_domain_name
  auth_domain_name    = local.auth_domain_name
  hosted_zone_id      = local.hosted_zone_id
  acm_certificate_arn = local.acm_certificate_arn
}

module "data" {
  source = "./modules/data"

  name_prefix                               = "${var.project_name}-${var.environment}"
  aws_region                                = var.aws_region
  kms_key_arn                               = local.shared_kms_key_arn
  private_subnet_ids                        = module.network.private_subnet_ids
  rds_security_group_id                     = module.network.security_group_ids["rds"]
  app_bucket_name                           = var.app_bucket_name
  rds_instance_class                        = var.rds_instance_class
  rds_engine_version                        = var.rds_engine_version
  allow_task_role_assumption_principal_arns = var.allow_task_role_assumption_principal_arns
}

module "services" {
  source = "./modules/services"

  name_prefix                = "${var.project_name}-${var.environment}"
  project_name               = var.project_name
  environment                = var.environment
  aws_region                 = var.aws_region
  kms_key_arn                = local.shared_kms_key_arn
  ecr_repository_urls        = local.shared_ecr_repository_urls
  image_tag                  = var.image_tag
  fargate_cpu_architecture   = var.fargate_cpu_architecture
  public_subnet_ids          = module.network.public_subnet_ids
  security_group_ids         = module.network.security_group_ids
  target_group_arns          = module.network.target_group_arns
  cloudmap_service_arns      = module.network.cloudmap_service_arns
  core_api_internal_url      = module.network.core_api_internal_url
  keycloak_internal_url      = module.network.keycloak_internal_url
  nginx_resolver_ip          = var.nginx_resolver_ip
  console_domain_name        = local.console_domain_name
  auth_domain_name           = local.auth_domain_name
  app_bucket_name            = module.data.app_bucket_name
  rds_address                = module.data.rds_address
  rds_port                   = module.data.rds_port
  rds_master_user_secret_arn = module.data.rds_master_user_secret_arn
  app_secret_arns            = module.data.app_secret_arns
  task_role_arns             = module.data.task_role_arns
  execution_role_arns        = module.data.execution_role_arns
  notification_from_email    = var.notification_from_email
  service_desired_counts     = var.service_desired_counts
  enable_execute_command     = var.enable_execute_command
  request_queue_name         = module.data.sqs_queue_names["analysis_requests"]
  log_retention_days         = var.log_retention_days
  enable_telemetry_sidecars  = var.enable_telemetry_sidecars
  adot_collector_image       = var.adot_collector_image
}

module "observability" {
  source = "./modules/observability"

  name_prefix               = "${var.project_name}-${var.environment}"
  aws_region                = var.aws_region
  kms_key_arn               = local.shared_kms_key_arn
  sqs_queue_names           = module.data.sqs_queue_names
  alarm_notification_emails = var.alarm_notification_emails
  enable_promql_app_alarms  = var.enable_promql_app_alarms
  enable_import_lag_alarm   = var.enable_import_lag_alarm
}
