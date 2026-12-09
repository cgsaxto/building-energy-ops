mock_provider "aws" {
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
}

variables {
  name_prefix = "energyops-demo"
}

run "network_without_public_dns_enforces_adr0026_and_destroys_cleanly" {
  command = apply

  module {
    source = "./modules/network"
  }

  # 1. VPC DNS & 2+2 subnet topology (no NAT Gateway, no map_public_ip_on_launch)
  assert {
    condition     = aws_vpc.main.cidr_block == "10.42.0.0/16" && aws_vpc.main.enable_dns_support == true && aws_vpc.main.enable_dns_hostnames == true
    error_message = "VPC must use 10.42.0.0/16 with enable_dns_support and enable_dns_hostnames enabled."
  }

  assert {
    condition     = length(aws_subnet.public) == 2 && length(aws_subnet.private) == 2 && alltrue([for s in aws_subnet.public : s.map_public_ip_on_launch == false]) && alltrue([for s in aws_subnet.private : s.map_public_ip_on_launch == false])
    error_message = "VPC must define 2 public and 2 private subnets with map_public_ip_on_launch = false."
  }

  assert {
    condition     = aws_route.public_internet.route_table_id == aws_route_table.public.id && aws_route.public_internet.destination_cidr_block == "0.0.0.0/0"
    error_message = "Only the public route table may route 0.0.0.0/0 to the Internet Gateway."
  }

  # 2. Free S3 Gateway Endpoint attached to BOTH public and private route tables
  assert {
    condition = (
      aws_vpc_endpoint.s3.service_name == "com.amazonaws.eu-west-1.s3" &&
      aws_vpc_endpoint.s3.vpc_endpoint_type == "Gateway" &&
      length(aws_vpc_endpoint.s3.route_table_ids) == 2 &&
      contains(aws_vpc_endpoint.s3.route_table_ids, aws_route_table.public.id) &&
      contains(aws_vpc_endpoint.s3.route_table_ids, aws_route_table.private.id)
    )
    error_message = "Free S3 Gateway Endpoint must be associated with both public and private route tables."
  }

  # 3. Cloud Map private DNS (A records) and VPC+2 resolver output
  assert {
    condition = (
      aws_service_discovery_private_dns_namespace.internal.name == "energyops.internal" &&
      length(aws_service_discovery_service.internal) == 2 &&
      alltrue([for svc in aws_service_discovery_service.internal : svc.dns_config[0].dns_records[0].type == "A" && svc.dns_config[0].dns_records[0].ttl == 10]) &&
      output.vpc_dns_resolver_ip == "10.42.0.2" &&
      output.core_api_internal_url == "http://core-api.energyops.internal:8080" &&
      output.keycloak_internal_url == "http://keycloak.energyops.internal:8080"
    )
    error_message = "Cloud Map private DNS must expose A records for core-api and keycloak plus VPC+2 resolver IP."
  }

  # 4. Completion condition: ports 8081, 9100, and 4318 have ZERO external or cross-task ingress rules
  #    and NEVER appear on any ALB target group or target-group health check.
  assert {
    condition = alltrue([
      for r in concat(
        values(aws_vpc_security_group_ingress_rule.alb_https),
        values(aws_vpc_security_group_ingress_rule.alb_http),
        values(aws_vpc_security_group_ingress_rule.internal),
        ) : alltrue([
          for forbidden_port in [8081, 9100, 4318] : !(r.from_port <= forbidden_port && r.to_port >= forbidden_port)
      ])
    ])
    error_message = "Observability ports 8081, 9100, and 4318 must never appear in any Security Group ingress rule."
  }

  assert {
    condition = alltrue([
      for tg in [aws_lb_target_group.web, aws_lb_target_group.keycloak] : (
        !contains([8081, 9100, 4318], tg.port) &&
        !contains(["8081", "9100", "4318"], tg.health_check[0].port)
      )
    ])
    error_message = "No ALB target group or target-group health check may route to observability ports 8081, 9100, or 4318."
  }

  # 5. External CIDR ingress allowed ONLY on ALB ports 443 and 80; all internal ingress strictly SG-to-SG
  assert {
    condition = (
      length(aws_vpc_security_group_ingress_rule.alb_https) == 1 &&
      length(aws_vpc_security_group_ingress_rule.alb_http) == 1 &&
      alltrue([for r in values(aws_vpc_security_group_ingress_rule.alb_https) : r.security_group_id == aws_security_group.tier["alb"].id && r.from_port == 443 && r.to_port == 443]) &&
      alltrue([for r in values(aws_vpc_security_group_ingress_rule.alb_http) : r.security_group_id == aws_security_group.tier["alb"].id && r.from_port == 80 && r.to_port == 80]) &&
      alltrue([for r in values(aws_vpc_security_group_ingress_rule.internal) : r.cidr_ipv4 == null && r.referenced_security_group_id != null])
    )
    error_message = "Only ALB may accept external CIDR ingress (443/80); all internal ingress must reference source Security Groups."
  }

  # 6. Exact 10 allowed internal SG-to-SG ingress flows
  assert {
    condition = (
      length(aws_vpc_security_group_ingress_rule.internal) == 10 &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_web_http"].security_group_id == aws_security_group.tier["web"].id &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_web_http"].referenced_security_group_id == aws_security_group.tier["alb"].id &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_web_http"].from_port == 80 &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_keycloak_http"].security_group_id == aws_security_group.tier["keycloak"].id &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_keycloak_http"].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_keycloak_health"].security_group_id == aws_security_group.tier["keycloak"].id &&
      aws_vpc_security_group_ingress_rule.internal["alb_to_keycloak_health"].from_port == 9000 &&
      aws_vpc_security_group_ingress_rule.internal["web_to_core_api"].security_group_id == aws_security_group.tier["core-api"].id &&
      aws_vpc_security_group_ingress_rule.internal["web_to_core_api"].referenced_security_group_id == aws_security_group.tier["web"].id &&
      aws_vpc_security_group_ingress_rule.internal["web_to_core_api"].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.internal["core_api_to_keycloak"].security_group_id == aws_security_group.tier["keycloak"].id &&
      aws_vpc_security_group_ingress_rule.internal["core_api_to_keycloak"].referenced_security_group_id == aws_security_group.tier["core-api"].id &&
      aws_vpc_security_group_ingress_rule.internal["core_api_to_keycloak"].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.internal["core_api_to_rds"].security_group_id == aws_security_group.tier["rds"].id &&
      aws_vpc_security_group_ingress_rule.internal["core_api_to_rds"].from_port == 5432 &&
      aws_vpc_security_group_ingress_rule.internal["keycloak_to_rds"].security_group_id == aws_security_group.tier["rds"].id &&
      aws_vpc_security_group_ingress_rule.internal["keycloak_to_rds"].from_port == 5432 &&
      aws_vpc_security_group_ingress_rule.internal["db_init_to_rds"].security_group_id == aws_security_group.tier["rds"].id &&
      aws_vpc_security_group_ingress_rule.internal["db_init_to_rds"].referenced_security_group_id == aws_security_group.tier["db-init"].id &&
      aws_vpc_security_group_ingress_rule.internal["db_init_to_rds"].from_port == 5432 &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_core_api"].security_group_id == aws_security_group.tier["core-api"].id &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_core_api"].referenced_security_group_id == aws_security_group.tier["demo-runner"].id &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_core_api"].from_port == 8080 &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_keycloak"].security_group_id == aws_security_group.tier["keycloak"].id &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_keycloak"].referenced_security_group_id == aws_security_group.tier["demo-runner"].id &&
      aws_vpc_security_group_ingress_rule.internal["demo_runner_to_keycloak"].from_port == 8080
    )
    error_message = "Internal SG ingress rules must match the exact 10 flows specified in ADR-0026."
  }

  # 7. Zero ingress on analytics-worker, db-init, and demo-runner; zero egress on rds; no all-protocol (-1) egress
  assert {
    condition = alltrue([
      for r in concat(
        values(aws_vpc_security_group_ingress_rule.alb_https),
        values(aws_vpc_security_group_ingress_rule.alb_http),
        values(aws_vpc_security_group_ingress_rule.internal),
        ) : !contains([
          aws_security_group.tier["analytics-worker"].id,
          aws_security_group.tier["db-init"].id,
          aws_security_group.tier["demo-runner"].id,
      ], r.security_group_id)
    ])
    error_message = "analytics-worker, db-init, and demo-runner Security Groups must have zero ingress rules."
  }

  assert {
    condition = alltrue([
      for r in concat(
        values(aws_vpc_security_group_egress_rule.internal),
        values(aws_vpc_security_group_egress_rule.fargate_dns),
        values(aws_vpc_security_group_egress_rule.fargate_https),
        [aws_vpc_security_group_egress_rule.core_api_ses_smtp],
      ) : r.security_group_id != aws_security_group.tier["rds"].id && r.ip_protocol != "-1"
    ])
    error_message = "RDS must have zero egress rules and no Security Group may allow unrestricted all-protocol (-1) egress."
  }

  assert {
    condition = (
      aws_vpc_security_group_egress_rule.core_api_ses_smtp.security_group_id == aws_security_group.tier["core-api"].id &&
      aws_vpc_security_group_egress_rule.core_api_ses_smtp.from_port == 587 &&
      aws_vpc_security_group_egress_rule.core_api_ses_smtp.to_port == 587
    )
    error_message = "core-api must have scoped TCP 587 egress for Amazon SES STARTTLS SMTP."
  }

  # 8. ALB security hardening and zero-domain mode (no :443, :80 returns 503 fixed response)
  assert {
    condition = (
      aws_lb.main.drop_invalid_header_fields == true &&
      aws_lb.main.enable_deletion_protection == false &&
      aws_lb_target_group.web.port == 80 &&
      aws_lb_target_group.web.health_check[0].path == "/healthz" &&
      aws_lb_target_group.keycloak.port == 8080 &&
      aws_lb_target_group.keycloak.health_check[0].port == "9000" &&
      aws_lb_target_group.keycloak.health_check[0].path == "/health/ready" &&
      length(aws_lb_listener.https) == 0 &&
      length(aws_lb_listener_rule.keycloak) == 0 &&
      length(aws_lb_listener_rule.keycloak_deny_other) == 0 &&
      length(aws_route53_record.console) == 0 &&
      length(aws_route53_record.auth) == 0 &&
      aws_lb_listener.http.default_action[0].type == "fixed-response" &&
      aws_lb_listener.http.default_action[0].fixed_response[0].status_code == "503" &&
      output.alb_https_enabled == false
    )
    error_message = "When domain_name is null, ALB must skip :443/Route 53 and return 503 on :80 instead of plaintext login."
  }
}

run "network_with_console_and_auth_domains_enables_https_redirect_and_host_routing" {
  command = apply

  module {
    source = "./modules/network"
  }

  variables {
    console_domain_name = "console.example.test"
    auth_domain_name    = "auth.example.test"
    hosted_zone_id      = "Z0123456789ABCDEF"
    acm_certificate_arn = "arn:aws:acm:eu-west-1:123456789012:certificate/0192a000-0000-7000-8000-000000000001"
  }

  override_resource {
    target = aws_lb_target_group.web
    values = {
      arn = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:targetgroup/energyops-demo-web/1111111111111111"
    }
  }

  override_resource {
    target = aws_lb_target_group.keycloak
    values = {
      arn = "arn:aws:elasticloadbalancing:eu-west-1:123456789012:targetgroup/energyops-demo-keycloak/2222222222222222"
    }
  }

  assert {
    condition = (
      output.alb_https_enabled == true &&
      length(aws_lb_listener.https) == 1 &&
      aws_lb_listener.https[0].port == 443 &&
      aws_lb_listener.https[0].protocol == "HTTPS" &&
      aws_lb_listener.https[0].ssl_policy == "ELBSecurityPolicy-TLS13-1-2-Res-2021-06" &&
      aws_lb_listener.https[0].default_action[0].type == "forward" &&
      aws_lb_listener.https[0].default_action[0].target_group_arn == aws_lb_target_group.web.arn
    )
    error_message = "HTTPS listener must enforce TLS 1.3 policy and forward default traffic to the web target group."
  }

  assert {
    condition = (
      aws_lb_listener.http.default_action[0].type == "redirect" &&
      aws_lb_listener.http.default_action[0].redirect[0].port == "443" &&
      aws_lb_listener.http.default_action[0].redirect[0].protocol == "HTTPS" &&
      aws_lb_listener.http.default_action[0].redirect[0].status_code == "HTTP_301"
    )
    error_message = "HTTP :80 listener must permanently redirect (301) to HTTPS :443 when HTTPS is enabled."
  }

  assert {
    condition = (
      length(aws_lb_listener_rule.keycloak) == 1 &&
      aws_lb_listener_rule.keycloak[0].priority == 10 &&
      aws_lb_listener_rule.keycloak[0].action[0].target_group_arn == aws_lb_target_group.keycloak.arn &&
      anytrue([for c in aws_lb_listener_rule.keycloak[0].condition : length(c.host_header) > 0 && contains(c.host_header[0].values, "auth.example.test")]) &&
      anytrue([for c in aws_lb_listener_rule.keycloak[0].condition : length(c.path_pattern) > 0 && toset(c.path_pattern[0].values) == toset(["/realms/energyops/*", "/resources/*"])]) &&
      length(aws_lb_listener_rule.keycloak_deny_other) == 1 &&
      aws_lb_listener_rule.keycloak_deny_other[0].priority == 20 &&
      aws_lb_listener_rule.keycloak_deny_other[0].action[0].type == "fixed-response" &&
      aws_lb_listener_rule.keycloak_deny_other[0].action[0].fixed_response[0].status_code == "404" &&
      anytrue([for c in aws_lb_listener_rule.keycloak_deny_other[0].condition : length(c.host_header) > 0 && contains(c.host_header[0].values, "auth.example.test")])
    )
    error_message = "auth.example.test must allow only /realms/energyops/* and /resources/* at priority 10 and return 404 for all other paths (incl. /admin and /realms/master) at priority 20."
  }

  assert {
    condition = (
      length(aws_route53_record.console) == 1 &&
      aws_route53_record.console[0].name == "console.example.test" &&
      aws_route53_record.console[0].zone_id == "Z0123456789ABCDEF" &&
      length(aws_route53_record.auth) == 1 &&
      aws_route53_record.auth[0].name == "auth.example.test" &&
      aws_route53_record.auth[0].zone_id == "Z0123456789ABCDEF"
    )
    error_message = "Route 53 Alias A records must be created for both console.example.test and auth.example.test."
  }
}

run "network_supports_restricted_operator_alb_cidr" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    alb_ingress_cidrs = ["203.0.113.10/32"]
  }

  assert {
    condition = (
      keys(aws_vpc_security_group_ingress_rule.alb_https) == ["203.0.113.10/32"] &&
      keys(aws_vpc_security_group_ingress_rule.alb_http) == ["203.0.113.10/32"]
    )
    error_message = "ALB ingress must restrict cleanly to operator-supplied /32 CIDR blocks."
  }
}

run "network_rejects_non_16_vpc_cidr" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    vpc_cidr = "10.42.0.0/24"
  }

  expect_failures = [var.vpc_cidr]
}

run "network_rejects_empty_alb_ingress_cidrs" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    alb_ingress_cidrs = []
  }

  expect_failures = [var.alb_ingress_cidrs]
}

run "network_supports_spain_eu_south_2_default_azs_and_s3_endpoint" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    aws_region = "eu-south-2"
  }

  assert {
    condition = (
      aws_vpc_endpoint.s3.service_name == "com.amazonaws.eu-south-2.s3" &&
      aws_subnet.public["0"].availability_zone == "eu-south-2a" &&
      aws_subnet.public["1"].availability_zone == "eu-south-2b" &&
      aws_subnet.private["0"].availability_zone == "eu-south-2a" &&
      aws_subnet.private["1"].availability_zone == "eu-south-2b"
    )
    error_message = "Network module in eu-south-2 must default to eu-south-2a/b subnets and target com.amazonaws.eu-south-2.s3."
  }
}

run "network_rejects_azs_outside_eu_west_1" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    availability_zones = ["us-east-1a", "us-east-1b"]
  }

  expect_failures = [var.availability_zones]
}

run "network_rejects_cross_region_az_mismatch" {
  command = plan

  module {
    source = "./modules/network"
  }

  variables {
    aws_region         = "eu-south-2"
    availability_zones = ["eu-west-1a", "eu-west-1b"]
  }

  expect_failures = [var.availability_zones]
}
