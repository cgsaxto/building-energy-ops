# AWS Cloud Map private DNS (A records) for internal service discovery (ADR-0026).
# Chosen over ECS Service Connect because nginx queries VPC DNS directly via `resolver`,
# and Service Connect does not create a Route 53 private hosted zone.

locals {
  cloudmap_services = toset(["core-api", "keycloak"])
}

resource "aws_service_discovery_private_dns_namespace" "internal" {
  name        = var.cloudmap_namespace
  description = "Private DNS namespace for ${var.name_prefix} internal ECS services (ADR-0026)."
  vpc         = aws_vpc.main.id
}

resource "aws_service_discovery_service" "internal" {
  for_each = local.cloudmap_services

  name = each.key

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.internal.id
    routing_policy = "MULTIVALUE"

    dns_records {
      ttl  = 10
      type = "A"
    }
  }

  health_check_custom_config {}
}
