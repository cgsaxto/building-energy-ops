# SES stays in sandbox mode by default (ADR-0011): verified domain + verified recipient addresses.
# When domain_name is null, domain verification and public DKIM DNS records are skipped.

resource "aws_ses_domain_identity" "main" {
  count = local.manage_public_dns ? 1 : 0

  domain = var.domain_name
}

resource "aws_route53_record" "ses_verification" {
  count = local.manage_public_dns ? 1 : 0

  zone_id         = local.effective_hosted_zone_id
  name            = "_amazonses.${aws_ses_domain_identity.main[0].id}"
  type            = "TXT"
  ttl             = 600
  records         = [aws_ses_domain_identity.main[0].verification_token]
  allow_overwrite = true
}

resource "aws_ses_domain_identity_verification" "main" {
  count = local.manage_public_dns ? 1 : 0

  domain     = aws_ses_domain_identity.main[0].id
  depends_on = [aws_route53_record.ses_verification]
}

resource "aws_ses_domain_dkim" "main" {
  count = local.manage_public_dns ? 1 : 0

  domain = aws_ses_domain_identity.main[0].domain
}

resource "aws_route53_record" "ses_dkim" {
  count = local.manage_public_dns ? 3 : 0

  zone_id         = local.effective_hosted_zone_id
  name            = "${aws_ses_domain_dkim.main[0].dkim_tokens[count.index]}._domainkey.${var.domain_name}"
  type            = "CNAME"
  ttl             = 600
  records         = ["${aws_ses_domain_dkim.main[0].dkim_tokens[count.index]}.dkim.amazonses.com"]
  allow_overwrite = true
}

resource "aws_ses_email_identity" "recipient" {
  for_each = var.ses_verified_emails

  email = each.key
}
