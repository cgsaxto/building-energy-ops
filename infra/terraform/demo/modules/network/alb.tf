# Public Application Load Balancer, Target Groups, conditional HTTPS/HTTP listeners,
# and optional Route 53 Alias records (ADR-0026).
#
# When domain_name / hosted_zone_id / acm_certificate_arn are omitted (default US$0 mode):
# - :443 HTTPS listener and Route 53 Alias records are skipped.
# - :80 HTTP listener returns a 503 fixed response so plaintext HTTP login is never exposed.

locals {
  https_enabled = (
    var.console_domain_name != null &&
    var.hosted_zone_id != null &&
    var.acm_certificate_arn != null
  )

  auth_routing_enabled = local.https_enabled && var.auth_domain_name != null

  ordered_public_subnet_ids = [
    for idx in sort(keys(aws_subnet.public)) : aws_subnet.public[idx].id
  ]
}

resource "aws_lb" "main" {
  name                       = "${var.name_prefix}-alb"
  internal                   = false
  load_balancer_type         = "application"
  security_groups            = [aws_security_group.tier["alb"].id]
  subnets                    = local.ordered_public_subnet_ids
  drop_invalid_header_fields = true
  enable_deletion_protection = false

  tags = {
    Name = "${var.name_prefix}-alb"
  }
}

resource "aws_lb_target_group" "web" {
  name                 = "${var.name_prefix}-web"
  port                 = 80
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = aws_vpc.main.id
  deregistration_delay = 30

  health_check {
    enabled             = true
    path                = "/healthz"
    port                = "traffic-port"
    protocol            = "HTTP"
    matcher             = "200"
    interval            = 15
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = {
    Name = "${var.name_prefix}-web-tg"
  }
}

resource "aws_lb_target_group" "keycloak" {
  name                 = "${var.name_prefix}-keycloak"
  port                 = 8080
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = aws_vpc.main.id
  deregistration_delay = 30

  # Keycloak 26 serves /health/ready on its dedicated management port 9000.
  health_check {
    enabled             = true
    path                = "/health/ready"
    port                = "9000"
    protocol            = "HTTP"
    matcher             = "200"
    interval            = 30
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = {
    Name = "${var.name_prefix}-keycloak-tg"
  }
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.main.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type = local.https_enabled ? "redirect" : "fixed-response"

    dynamic "redirect" {
      for_each = local.https_enabled ? [1] : []
      content {
        port        = "443"
        protocol    = "HTTPS"
        status_code = "HTTP_301"
      }
    }

    dynamic "fixed_response" {
      for_each = local.https_enabled ? [] : [1]
      content {
        content_type = "text/plain"
        message_body = "HTTPS domain and ACM certificate are not configured for this demo stack."
        status_code  = "503"
      }
    }
  }
}

resource "aws_lb_listener" "https" {
  count = local.https_enabled ? 1 : 0

  load_balancer_arn = aws_lb.main.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-Res-2021-06"
  certificate_arn   = var.acm_certificate_arn

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.web.arn
  }
}

resource "aws_lb_listener_rule" "keycloak" {
  count = local.auth_routing_enabled ? 1 : 0

  listener_arn = aws_lb_listener.https[0].arn
  priority     = 10

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.keycloak.arn
  }

  condition {
    host_header {
      values = [var.auth_domain_name]
    }
  }

  # Expose ONLY the energyops realm and static theme resources on the public auth domain;
  # /admin, /realms/master, and all other paths fall through to priority 20 (404).
  condition {
    path_pattern {
      values = [
        "/realms/energyops/*",
        "/resources/*",
      ]
    }
  }
}

resource "aws_lb_listener_rule" "keycloak_deny_other" {
  count = local.auth_routing_enabled ? 1 : 0

  listener_arn = aws_lb_listener.https[0].arn
  priority     = 20

  action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      message_body = "Not Found"
      status_code  = "404"
    }
  }

  condition {
    host_header {
      values = [var.auth_domain_name]
    }
  }
}

resource "aws_route53_record" "console" {
  count = local.https_enabled ? 1 : 0

  zone_id = var.hosted_zone_id
  name    = var.console_domain_name
  type    = "A"

  alias {
    name                   = aws_lb.main.dns_name
    zone_id                = aws_lb.main.zone_id
    evaluate_target_health = true
  }
}

resource "aws_route53_record" "auth" {
  count = local.auth_routing_enabled ? 1 : 0

  zone_id = var.hosted_zone_id
  name    = var.auth_domain_name
  type    = "A"

  alias {
    name                   = aws_lb.main.dns_name
    zone_id                = aws_lb.main.zone_id
    evaluate_target_health = true
  }
}
