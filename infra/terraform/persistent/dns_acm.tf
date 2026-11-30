locals {
  manage_public_dns        = var.domain_name != null
  create_hosted_zone       = local.manage_public_dns && var.hosted_zone_id == null
  effective_hosted_zone_id = local.create_hosted_zone ? aws_route53_zone.public[0].zone_id : var.hosted_zone_id
  certificate_domains      = local.manage_public_dns ? toset(compact([var.domain_name, var.auth_domain_name])) : toset([])
}

resource "aws_route53_zone" "public" {
  count = local.create_hosted_zone ? 1 : 0

  name    = var.domain_name
  comment = "Public DNS zone for ${var.project_name} (shared across demo lifetimes)"

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_acm_certificate" "main" {
  count = local.manage_public_dns ? 1 : 0

  domain_name               = var.domain_name
  subject_alternative_names = var.auth_domain_name != null ? [var.auth_domain_name] : []
  validation_method         = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

resource "aws_route53_record" "acm_validation" {
  for_each = local.certificate_domains

  zone_id         = local.effective_hosted_zone_id
  allow_overwrite = true
  ttl             = 60

  name = one([
    for dvo in aws_acm_certificate.main[0].domain_validation_options :
    dvo.resource_record_name if dvo.domain_name == each.key
  ])
  type = one([
    for dvo in aws_acm_certificate.main[0].domain_validation_options :
    dvo.resource_record_type if dvo.domain_name == each.key
  ])
  records = [one([
    for dvo in aws_acm_certificate.main[0].domain_validation_options :
    dvo.resource_record_value if dvo.domain_name == each.key
  ])]
}

resource "aws_acm_certificate_validation" "main" {
  count = local.manage_public_dns ? 1 : 0

  certificate_arn         = aws_acm_certificate.main[0].arn
  validation_record_fqdns = [for record in aws_route53_record.acm_validation : record.fqdn]
}
