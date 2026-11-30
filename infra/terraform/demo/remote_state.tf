# Read-only reference to infra/terraform/persistent remote state.
# Because persistent owns all shared resources in persistent/terraform.tfstate with
# prevent_destroy = true, running `terraform destroy` in this stack only destroys
# disposable demo resources.
data "terraform_remote_state" "persistent" {
  backend = "s3"

  config = {
    bucket = var.persistent_state_bucket
    key    = var.persistent_state_key
    region = var.aws_region
  }
}

locals {
  persistent_outputs = data.terraform_remote_state.persistent.outputs

  shared_kms_key_arn         = try(local.persistent_outputs.kms_key_arn, null)
  shared_ecr_repository_urls = try(local.persistent_outputs.ecr_repository_urls, {})
  console_domain_name        = try(local.persistent_outputs.domain_name, null)
  auth_domain_name           = try(local.persistent_outputs.auth_domain_name, null)
  hosted_zone_id             = try(local.persistent_outputs.hosted_zone_id, null)
  acm_certificate_arn        = try(local.persistent_outputs.acm_certificate_arn, null)
  ses_domain_identity_arn    = try(local.persistent_outputs.ses_domain_identity_arn, null)

  # Public Route 53 alias records and HTTPS listeners are enabled only when the persistent
  # stack configured a public domain, hosted zone, and validated ACM certificate.
  public_dns_enabled = (
    local.console_domain_name != null &&
    local.hosted_zone_id != null &&
    local.acm_certificate_arn != null
  )
}
