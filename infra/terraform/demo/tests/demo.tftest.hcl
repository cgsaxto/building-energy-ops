mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
      arn        = "arn:aws:sts::123456789012:assumed-role/AWSReservedSSO_Admin/local-test"
      user_id    = "AROAEXAMPLE:local-test"
    }
  }

  mock_resource "aws_resourcegroups_group" {
    defaults = {
      arn = "arn:aws:resource-groups:eu-west-1:123456789012:group/energyops-demo"
    }
  }

  mock_resource "aws_lb" {
    defaults = {
      arn      = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:loadbalancer/app/energyops-demo-alb/0123456789abcdef"
      dns_name = "energyops-demo-alb-123456789.eu-west-1.elb.amazonaws.com"
      zone_id  = "Z32O12XQLNTSW2"
    }
  }

  mock_resource "aws_lb_target_group" {
    defaults = {
      arn = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:targetgroup/energyops-demo-tg/0123456789abcdef"
    }
  }

  mock_resource "aws_lb_listener" {
    defaults = {
      arn = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:listener/app/energyops-demo-alb/0123456789abcdef/fedcba9876543210"
    }
  }

  mock_resource "aws_s3_bucket" {
    defaults = {
      id  = "energyops-demo-data-123456789012-eu-west-1"
      arn = "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1"
    }
  }

  mock_resource "aws_sqs_queue" {
    defaults = {
      arn = "arn:aws:sqs:eu-west-1:123456789012:mock-queue"
      url = "https://sqs.eu-west-1.amazonaws.com/123456789012/mock-queue"
    }
  }

  mock_resource "aws_db_instance" {
    defaults = {
      address  = "energyops-demo-postgres.abcdefghijkl.eu-west-1.rds.amazonaws.com"
      endpoint = "energyops-demo-postgres.abcdefghijkl.eu-west-1.rds.amazonaws.com:5432"
      port     = 5432
      master_user_secret = [
        {
          kms_key_id    = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
          secret_arn    = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
          secret_status = "active"
        }
      ]
    }
  }

  mock_resource "aws_service_discovery_service" {
    defaults = {
      arn = "arn:aws:servicediscovery:eu-west-1:123456789012:service/srv-0123456789abcdef"
    }
  }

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

  mock_resource "aws_iam_role" {
    defaults = {
      arn = "arn:aws:iam::123456789012:role/energyops-demo-mock"
    }
  }

  mock_resource "aws_secretsmanager_secret" {
    defaults = {
      arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/mock-AbCdEf"
    }
  }

  mock_resource "aws_appautoscaling_policy" {
    defaults = {
      arn = "arn:aws:autoscaling:eu-west-1:123456789012:scalingPolicy:0192a000-0000-7000-8000-000000000001:resource/ecs/service/energyops-demo-cluster/energyops-demo-analytics-worker:policyName/mock"
    }
  }

  mock_resource "aws_sns_topic" {
    defaults = {
      arn = "arn:aws:sns:eu-west-1:123456789012:energyops-demo-alerts"
    }
  }
}

variables {
  persistent_state_bucket = "energyops-tfstate-123456789012-eu-west-1"
  image_tag               = "93aea5c"
}

run "applies_and_destroys_cleanly_without_public_dns" {
  command = apply

  override_data {
    target = data.terraform_remote_state.persistent
    values = {
      outputs = {
        aws_region  = "eu-west-1"
        kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
        ecr_repository_urls = {
          core-api    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/core-api"
          analytics   = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/analytics"
          web         = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/web"
          keycloak    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/keycloak"
          db-init     = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/db-init"
          demo-runner = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/demo-runner"
        }
        domain_name             = null
        auth_domain_name        = null
        hosted_zone_id          = null
        acm_certificate_arn     = null
        ses_domain_identity_arn = null
      }
    }
  }

  assert {
    condition     = output.stack == "demo" && output.aws_region == "eu-west-1"
    error_message = "Demo stack must report stack='demo' and region='eu-west-1'."
  }

  assert {
    condition     = output.persistent_state_source == "s3://energyops-tfstate-123456789012-eu-west-1/persistent/terraform.tfstate"
    error_message = "Demo stack must consume persistent/terraform.tfstate read-only."
  }

  assert {
    condition     = output.public_dns_enabled == false && output.console_domain_name == null && output.hosted_zone_id == null && output.acm_certificate_arn == null
    error_message = "When persistent domain_name is null, demo must disable public DNS/TLS wiring."
  }

  assert {
    condition     = output.shared_kms_key_arn == "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099" && length(output.shared_ecr_repository_urls) == 6
    error_message = "Demo stack must read shared KMS key ARN and all 6 ECR URLs from persistent remote state."
  }

  assert {
    condition     = aws_resourcegroups_group.demo.name == "energyops-demo" && strcontains(aws_resourcegroups_group.demo.resource_query[0].query, "\"Disposable\"") && strcontains(aws_resourcegroups_group.demo.resource_query[0].query, "\"demo\"")
    error_message = "Disposable resource group must filter for Stack=demo and Disposable=true tags."
  }

  assert {
    condition     = output.alb_https_enabled == false && output.vpc_dns_resolver_ip == "10.42.0.2" && output.core_api_internal_url == "http://core-api.energyops.internal:8080" && length(output.public_subnet_ids) == 2 && length(output.private_subnet_ids) == 2 && length(output.security_group_ids) == 8
    error_message = "Demo root must wire modules/network cleanly with 2+2 subnets, 8 tier SGs, Cloud Map URLs, and HTTPS disabled when domain_name is null."
  }

  assert {
    condition     = output.app_bucket_name == "energyops-demo-data-123456789012-eu-west-1" && length(output.sqs_queue_arns) == 4 && length(output.app_secret_arns) == 6 && length(output.task_role_arns) == 6 && length(output.execution_role_arns) == 6 && output.rds_master_user_secret_arn != null
    error_message = "Demo root must wire modules/data cleanly with app bucket, 4 SQS queues, 6 secret containers, RDS master secret ARN, and 6 task/execution role pairs."
  }

  assert {
    condition     = output.ecs_cluster_name == "energyops-demo-cluster" && length(output.ecs_service_names) == 4 && length(output.ecs_task_definition_arns) == 6 && length(output.log_group_names) == 7 && length(output.sqs_queue_names) == 4 && length(output.worker_scaling_alarm_names) == 2
    error_message = "Demo root must wire modules/services cleanly with 4 ECS services, 6 task definitions (incl. db-init & demo-runner), 7 KMS log groups (incl. otel-collector & demo-runner), 4 SQS queue names, and 2 worker scaling alarms."
  }

  assert {
    condition     = output.alerts_topic_arn == "arn:aws:sns:eu-west-1:123456789012:energyops-demo-alerts" && length(output.operational_alarm_names) == 7 && output.import_lag_alarm_enabled == false
    error_message = "Demo root must wire modules/observability with KMS SNS topic, 7 operational alarms (4 SQS/DLQ + 3 NFR-05 PromQL), and ImportLagHigh disabled by default."
  }
}

run "consumes_persistent_console_example_test_outputs" {
  command = apply

  override_data {
    target = data.terraform_remote_state.persistent
    values = {
      outputs = {
        aws_region  = "eu-west-1"
        kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
        ecr_repository_urls = {
          core-api    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/core-api"
          analytics   = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/analytics"
          web         = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/web"
          keycloak    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/keycloak"
          db-init     = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/db-init"
          demo-runner = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/demo-runner"
        }
        domain_name             = "console.example.test"
        auth_domain_name        = "auth.example.test"
        hosted_zone_id          = "Z0123456789ABCDEF"
        acm_certificate_arn     = "arn:aws:acm:eu-west-1:123456789012:certificate/0192a000-0000-7000-8000-000000000001"
        ses_domain_identity_arn = "arn:aws:ses:eu-west-1:123456789012:identity/console.example.test"
      }
    }
  }

  assert {
    condition     = output.public_dns_enabled == true && output.console_domain_name == "console.example.test" && output.auth_domain_name == "auth.example.test" && output.hosted_zone_id == "Z0123456789ABCDEF"
    error_message = "When persistent supplies domain_name, hosted_zone_id, and acm_certificate_arn, public_dns_enabled must be true."
  }

  assert {
    condition     = output.acm_certificate_arn == "arn:aws:acm:eu-west-1:123456789012:certificate/0192a000-0000-7000-8000-000000000001" && output.ses_domain_identity_arn == "arn:aws:ses:eu-west-1:123456789012:identity/console.example.test" && output.alb_https_enabled == true
    error_message = "Demo stack must surface validated ACM certificate/SES ARNs and enable ALB HTTPS routing when persistent provides public DNS outputs."
  }
}

run "disables_public_dns_when_acm_certificate_missing" {
  command = plan

  override_data {
    target = data.terraform_remote_state.persistent
    values = {
      outputs = {
        aws_region  = "eu-west-1"
        kms_key_arn = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
        ecr_repository_urls = {
          core-api    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/core-api"
          analytics   = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/analytics"
          web         = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/web"
          keycloak    = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/keycloak"
          db-init     = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/db-init"
          demo-runner = "123456789012.dkr.ecr.eu-west-1.amazonaws.com/energyops/demo-runner"
        }
        domain_name             = "console.example.test"
        auth_domain_name        = null
        hosted_zone_id          = "Z0123456789ABCDEF"
        acm_certificate_arn     = null
        ses_domain_identity_arn = null
      }
    }
  }

  assert {
    condition     = output.public_dns_enabled == false
    error_message = "public_dns_enabled must remain false unless domain_name, hosted_zone_id, and acm_certificate_arn are all present."
  }
}

run "rejects_colliding_state_key" {
  command = plan

  variables {
    persistent_state_key = "demo/terraform.tfstate"
  }

  expect_failures = [var.persistent_state_key]
}

run "plans_cleanly_in_spain_eu_south_2" {
  command = plan

  variables {
    aws_region              = "eu-south-2"
    persistent_state_bucket = "energyops-tfstate-123456789012-eu-south-2"
  }

  override_data {
    target = data.terraform_remote_state.persistent
    values = {
      outputs = {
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
        domain_name             = null
        auth_domain_name        = null
        hosted_zone_id          = null
        acm_certificate_arn     = null
        ses_domain_identity_arn = null
      }
    }
  }

  assert {
    condition     = output.aws_region == "eu-south-2" && output.persistent_state_source == "s3://energyops-tfstate-123456789012-eu-south-2/persistent/terraform.tfstate"
    error_message = "Demo root stack must plan cleanly in Spain (eu-south-2) with default eu-south-2a/b AZs (ADR-0027)."
  }
}

run "rejects_region_outside_eu_west_1" {
  command = plan

  variables {
    aws_region = "us-east-1"
  }

  expect_failures = [var.aws_region]
}

run "rejects_mismatched_region_and_azs" {
  command = plan

  variables {
    aws_region         = "eu-south-2"
    availability_zones = ["eu-west-1a", "eu-west-1b"]
  }

  override_data {
    target = data.terraform_remote_state.persistent
    values = {
      outputs = {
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
        domain_name             = null
        auth_domain_name        = null
        hosted_zone_id          = null
        acm_certificate_arn     = null
        ses_domain_identity_arn = null
      }
    }
  }

  expect_failures = [var.availability_zones]
}

run "rejects_invalid_state_bucket_name" {
  command = plan

  variables {
    persistent_state_bucket = "INVALID_BUCKET!"
  }

  expect_failures = [var.persistent_state_bucket]
}
