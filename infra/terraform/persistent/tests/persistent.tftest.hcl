mock_provider "aws" {
  override_during = plan

  mock_data "aws_caller_identity" {
    defaults = {
      account_id = "123456789012"
      arn        = "arn:aws:sts::123456789012:assumed-role/AWSReservedSSO_Admin/local-test"
      user_id    = "AROAEXAMPLE:local-test"
    }
  }

  mock_resource "aws_s3_bucket" {
    defaults = {
      id  = "energyops-tfstate-123456789012-eu-west-1"
      arn = "arn:aws:s3:::energyops-tfstate-123456789012-eu-west-1"
    }
  }

  mock_resource "aws_kms_key" {
    defaults = {
      key_id = "0192a000-0000-7000-8000-000000000099"
      arn    = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
    }
  }

  mock_resource "aws_iam_openid_connect_provider" {
    defaults = {
      arn = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
    }
  }

  mock_resource "aws_acm_certificate" {
    defaults = {
      arn = "arn:aws:acm:eu-west-1:123456789012:certificate/0192a000-0000-7000-8000-000000000001"
      domain_validation_options = [
        {
          domain_name           = "console.example.test"
          resource_record_name  = "_acme-console.console.example.test."
          resource_record_type  = "CNAME"
          resource_record_value = "_val-console.acm-validations.aws."
        },
        {
          domain_name           = "auth.example.test"
          resource_record_name  = "_acme-auth.auth.example.test."
          resource_record_type  = "CNAME"
          resource_record_value = "_val-auth.acm-validations.aws."
        }
      ]
    }
  }

  mock_resource "aws_ses_domain_dkim" {
    defaults = {
      dkim_tokens = ["dkimtok1", "dkimtok2", "dkimtok3"]
    }
  }
}

run "defaults_skip_public_dns_acm_ses_domain_and_budget" {
  command = plan

  assert {
    condition     = aws_s3_bucket.tfstate.bucket == "energyops-tfstate-123456789012-eu-west-1"
    error_message = "Default state bucket name should incorporate project, account ID, and region."
  }

  assert {
    condition     = aws_s3_bucket_versioning.tfstate.versioning_configuration[0].status == "Enabled"
    error_message = "State bucket must enable versioning."
  }

  assert {
    condition     = aws_s3_bucket_public_access_block.tfstate.block_public_acls && aws_s3_bucket_public_access_block.tfstate.block_public_policy && aws_s3_bucket_public_access_block.tfstate.ignore_public_acls && aws_s3_bucket_public_access_block.tfstate.restrict_public_buckets
    error_message = "State bucket must block all public access (Threat Model T7)."
  }

  assert {
    condition     = one(aws_s3_bucket_server_side_encryption_configuration.tfstate.rule).apply_server_side_encryption_by_default[0].sse_algorithm == "aws:kms"
    error_message = "State bucket must use KMS server-side encryption."
  }

  assert {
    condition     = strcontains(aws_s3_bucket_policy.tfstate.policy, "DenyInsecureTransport") && strcontains(aws_s3_bucket_policy.tfstate.policy, "aws:SecureTransport")
    error_message = "State bucket policy must deny non-TLS transport (Threat Model T7)."
  }

  assert {
    condition = (
      aws_kms_key.main.enable_key_rotation == true &&
      strcontains(aws_kms_key.main.policy, "arn:aws:iam::123456789012:root") &&
      strcontains(aws_kms_key.main.policy, "logs.eu-west-1.amazonaws.com") &&
      strcontains(aws_kms_key.main.policy, "cloudwatch.amazonaws.com") &&
      strcontains(aws_kms_key.main.policy, "aws:SourceAccount") &&
      strcontains(aws_kms_key.main.policy, "arn:aws:cloudwatch:eu-west-1:123456789012:alarm:*")
    )
    error_message = "Shared KMS key must enable rotation and grant account root + scoped CloudWatch Logs and CloudWatch Alarm SNS access."
  }

  assert {
    condition     = length(aws_ecr_repository.service) == 6 && alltrue([for r in aws_ecr_repository.service : r.image_tag_mutability == "IMMUTABLE" && r.image_scanning_configuration[0].scan_on_push == true && r.encryption_configuration[0].encryption_type == "KMS"])
    error_message = "All six ECR repositories (core-api, analytics, web, keycloak, db-init, demo-runner) must be immutable, scan on push, and use KMS encryption."
  }

  assert {
    condition     = length(aws_route53_zone.public) == 0 && length(aws_acm_certificate.main) == 0 && length(aws_acm_certificate_validation.main) == 0 && length(aws_route53_record.acm_validation) == 0
    error_message = "When domain_name is null, Route 53 and ACM resources must be skipped."
  }

  assert {
    condition     = length(aws_ses_domain_identity.main) == 0 && length(aws_route53_record.ses_verification) == 0 && length(aws_route53_record.ses_dkim) == 0
    error_message = "When domain_name is null, SES domain identity and DNS records must be skipped."
  }

  assert {
    condition     = length(aws_budgets_budget.monthly) == 0
    error_message = "When budget_alert_emails is empty, no budget resource should be planned."
  }

  assert {
    condition     = aws_iam_openid_connect_provider.github.url == "https://token.actions.githubusercontent.com" && aws_iam_role.github_plan.name == "energyops-github-actions-plan"
    error_message = "GitHub OIDC provider and read-only plan role must be planned."
  }

  assert {
    condition = (
      strcontains(aws_iam_role.github_plan.assume_role_policy, "repo:cgsaxto/building-energy-ops:environment:terraform-plan") &&
      !strcontains(aws_iam_role.github_plan.assume_role_policy, "repo:cgsaxto/building-energy-ops:pull_request") &&
      !strcontains(aws_iam_role.github_plan.assume_role_policy, "repo:cgsaxto/building-energy-ops:*")
    )
    error_message = "GitHub OIDC trust policy must scope subjects strictly to environment:terraform-plan without unscoped pull_request or wildcard '*'."
  }

  assert {
    condition = (
      strcontains(aws_iam_role_policy.github_plan_state.policy, "/*.tflock") &&
      !strcontains(aws_iam_role_policy.github_plan_state.policy, "*.tfstate") &&
      strcontains(aws_iam_role_policy.github_plan_state.policy, "DenyNonStateS3ObjectReads") &&
      strcontains(aws_iam_role_policy.github_plan_state.policy, "DenySecretAndDbLogReads") &&
      strcontains(aws_iam_role_policy.github_plan_state.policy, "kms:ViaService") &&
      strcontains(aws_iam_role_policy.github_plan_state.policy, "kms:EncryptionContext:aws:s3:arn") &&
      aws_iam_role_policy_attachment.github_plan_readonly.policy_arn == "arn:aws:iam::aws:policy/ReadOnlyAccess"
    )
    error_message = "GitHub plan role must restrict KMS decrypt to the state bucket, explicitly deny reading non-state S3 objects and Secrets Manager values, and write/delete only *.tflock."
  }

  assert {
    condition = (
      length(aws_cloudwatch_log_resource_policy.xray_transaction_search) == 1 &&
      strcontains(aws_cloudwatch_log_resource_policy.xray_transaction_search[0].policy_document, "xray.amazonaws.com") &&
      strcontains(aws_cloudwatch_log_resource_policy.xray_transaction_search[0].policy_document, "log-group:aws/spans:*") &&
      strcontains(aws_cloudwatch_log_resource_policy.xray_transaction_search[0].policy_document, "aws:SourceAccount") &&
      strcontains(aws_cloudwatch_log_resource_policy.xray_transaction_search[0].policy_document, "arn:aws:xray:eu-west-1:123456789012:*") &&
      length(aws_xray_trace_segment_destination.main) == 1 &&
      aws_xray_trace_segment_destination.main[0].destination == "CloudWatchLogs" &&
      length(aws_xray_indexing_rule.default) == 1 &&
      aws_xray_indexing_rule.default[0].name == "Default" &&
      aws_xray_indexing_rule.default[0].rule[0].probabilistic[0].desired_sampling_percentage == 100
    )
    error_message = "Persistent stack must enable account-level X-Ray Transaction Search (CloudWatchLogs + aws/spans resource policy + 100% default indexing)."
  }
}

run "with_console_example_test_creates_dns_acm_ses_and_budget" {
  command = plan

  variables {
    domain_name         = "console.example.test"
    auth_domain_name    = "auth.example.test"
    budget_alert_emails = ["ops@example.test"]
    monthly_budget_usd  = 20
    ses_verified_emails = ["fm.cork@example.test"]
  }

  assert {
    condition     = length(aws_route53_zone.public) == 1 && aws_route53_zone.public[0].name == "console.example.test"
    error_message = "Setting domain_name without hosted_zone_id must plan a Route 53 hosted zone."
  }

  assert {
    condition     = length(aws_acm_certificate.main) == 1 && aws_acm_certificate.main[0].domain_name == "console.example.test" && contains(aws_acm_certificate.main[0].subject_alternative_names, "auth.example.test") && aws_acm_certificate.main[0].validation_method == "DNS"
    error_message = "ACM certificate must cover console.example.test and auth.example.test with DNS validation."
  }

  assert {
    condition     = length(aws_route53_record.acm_validation) == 2 && aws_route53_record.acm_validation["console.example.test"].name == "_acme-console.console.example.test." && aws_route53_record.acm_validation["auth.example.test"].name == "_acme-auth.auth.example.test." && length(aws_acm_certificate_validation.main) == 1
    error_message = "ACM DNS validation must plan records for both domains and a certificate validation resource."
  }

  assert {
    condition     = length(aws_ses_domain_identity.main) == 1 && aws_ses_domain_identity.main[0].domain == "console.example.test" && length(aws_route53_record.ses_verification) == 1 && length(aws_route53_record.ses_dkim) == 3 && aws_route53_record.ses_dkim[0].name == "dkimtok1._domainkey.console.example.test" && length(aws_ses_email_identity.recipient) == 1
    error_message = "SES must plan domain verification, 3 DKIM CNAME records, and verified sandbox recipient."
  }

  assert {
    condition     = length(aws_budgets_budget.monthly) == 1 && aws_budgets_budget.monthly[0].limit_amount == "20" && aws_budgets_budget.monthly[0].time_unit == "MONTHLY" && length(aws_budgets_budget.monthly[0].notification) == 4
    error_message = "AWS Budgets must plan a monthly USD 20 budget with 4 alert thresholds (50%/80%/100% actual + 100% forecasted)."
  }
}

run "with_existing_hosted_zone_reuses_zone_without_creating_new_one" {
  command = plan

  variables {
    domain_name    = "console.example.test"
    hosted_zone_id = "Z0123456789ABCDEF"
  }

  assert {
    condition     = length(aws_route53_zone.public) == 0
    error_message = "When hosted_zone_id is provided, Terraform must not create a duplicate Route 53 zone."
  }

  assert {
    condition     = length(aws_acm_certificate.main) == 1 && length(aws_route53_record.acm_validation) == 1 && aws_route53_record.acm_validation["console.example.test"].zone_id == "Z0123456789ABCDEF"
    error_message = "ACM validation record must target the caller-supplied hosted_zone_id."
  }

  assert {
    condition     = aws_route53_record.ses_verification[0].zone_id == "Z0123456789ABCDEF" && alltrue([for r in aws_route53_record.ses_dkim : r.zone_id == "Z0123456789ABCDEF"])
    error_message = "SES verification and DKIM records must target the caller-supplied hosted_zone_id."
  }
}

run "plans_cleanly_in_spain_eu_south_2" {
  command = plan

  variables {
    aws_region = "eu-south-2"
  }

  assert {
    condition     = output.aws_region == "eu-south-2" && aws_s3_bucket.tfstate.bucket == "energyops-tfstate-123456789012-eu-south-2"
    error_message = "Persistent stack must plan cleanly in Spain (eu-south-2) with region-scoped state bucket naming (ADR-0027)."
  }

  assert {
    condition = (
      strcontains(aws_kms_key.main.policy, "logs.eu-south-2.amazonaws.com") &&
      strcontains(aws_kms_key.main.policy, "arn:aws:cloudwatch:eu-south-2:123456789012:alarm:*") &&
      strcontains(aws_iam_role_policy.github_plan_state.policy, "s3.eu-south-2.amazonaws.com") &&
      strcontains(aws_cloudwatch_log_resource_policy.xray_transaction_search[0].policy_document, "arn:aws:xray:eu-south-2:123456789012:*")
    )
    error_message = "Persistent KMS, OIDC KMS ViaService, and X-Ray policies must scope cleanly to eu-south-2."
  }
}

run "rejects_region_outside_eu_west_1" {
  command = plan

  variables {
    aws_region = "us-east-1"
  }

  expect_failures = [var.aws_region]
}

run "rejects_hosted_zone_without_domain_name" {
  command = plan

  variables {
    hosted_zone_id = "Z0123456789ABCDEF"
  }

  expect_failures = [var.hosted_zone_id]
}

run "rejects_auth_domain_without_domain_name" {
  command = plan

  variables {
    auth_domain_name = "auth.example.test"
  }

  expect_failures = [var.auth_domain_name]
}

run "rejects_wildcard_github_oidc_ref" {
  command = plan

  variables {
    github_oidc_allowed_refs = ["ref:refs/heads/*"]
  }

  expect_failures = [var.github_oidc_allowed_refs]
}

run "rejects_unscoped_pull_request_oidc_ref" {
  command = plan

  variables {
    github_oidc_allowed_refs = ["pull_request"]
  }

  expect_failures = [var.github_oidc_allowed_refs]
}

run "rejects_out_of_range_xray_indexing_percentage" {
  command = plan

  variables {
    xray_indexing_percentage = 150
  }

  expect_failures = [var.xray_indexing_percentage]
}
