# Secrets Manager secret containers (Option A — ZERO secret values in Terraform state).
#
# Terraform provisions only the KMS-encrypted secret metadata and per-service IAM read policies;
# NO aws_secretsmanager_secret_version or random_password resources exist here so plaintext
# credentials can never enter demo/terraform.tfstate or terraform plan output.
#
# Before starting ECS tasks in Step 4, populate each secret out-of-band via AWS CLI:
#   aws secretsmanager put-secret-value --secret-id <arn> --secret-string ...
#
# recovery_window_in_days = 0 allows the disposable demo stack to be destroyed and recreated
# cleanly without 30-day secret-name collisions.

locals {
  app_secrets = {
    db_owner = {
      name        = "${var.name_prefix}/db/energyops-owner"
      description = "Flyway schema owner password (energyops_owner) for core-api and db-init"
    }
    db_app = {
      name        = "${var.name_prefix}/db/energyops-app"
      description = "Least-privilege runtime DB password (energyops_app) for core-api and db-init"
    }
    db_keycloak = {
      name        = "${var.name_prefix}/db/keycloak"
      description = "Isolated Keycloak database password (keycloak) for keycloak and db-init"
    }
    keycloak_admin = {
      name        = "${var.name_prefix}/keycloak/bootstrap-admin"
      description = "Keycloak bootstrap administrator credentials"
    }
    keycloak_clients = {
      name        = "${var.name_prefix}/keycloak/client-secrets"
      description = "Keycloak confidential client secrets (METER_INGESTION_CLIENT_SECRET, DEMO_RUNNER_CLIENT_SECRET)"
    }
    ses_smtp = {
      name        = "${var.name_prefix}/ses/smtp-credentials"
      description = "Amazon SES SMTP username and password for core-api notifications"
    }
  }
}

resource "aws_secretsmanager_secret" "app" {
  for_each = local.app_secrets

  name                    = each.value.name
  description             = each.value.description
  kms_key_id              = var.kms_key_arn
  recovery_window_in_days = 0
}
