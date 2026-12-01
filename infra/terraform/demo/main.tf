# Disposable zero-cost AWS Resource Group indexing every resource tagged with this demo
# stack. Useful for verifying zero leftover billable resources after `terraform destroy`,
# and intentionally has NO prevent_destroy lifecycle block.
#
# ADR-0011 / ADR-0026 module layout wired into this root:
#   - modules/network       (Step 2: VPC, 2+2 subnets, S3 Gateway Endpoint, Cloud Map, SGs, ALB)
#   - modules/data          (Step 3: RDS PostgreSQL 17, S3 buckets, SQS queues, Secrets)
#   - modules/services      (Step 4: ECS Fargate tasks, worker scale-from-0)
#   - modules/observability (Step 5: CloudWatch Logs/Alarms, ADOT OTLP tracing)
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
