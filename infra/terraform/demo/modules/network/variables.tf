variable "name_prefix" {
  description = "Short lowercase prefix for disposable demo network resources (kept <= 23 chars to respect AWS 32-char ALB/TG name limits)."
  type        = string

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,22}$", var.name_prefix))
    error_message = "name_prefix must be 2-23 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "aws_region" {
  description = "AWS region locked to eu-west-1 per ADR-0011 and ADR-0026."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = var.aws_region == "eu-west-1"
    error_message = "ADR-0011 restricts AWS deployments to eu-west-1 (Ireland) for EU data residency."
  }
}

variable "vpc_cidr" {
  description = "IPv4 /16 CIDR block for the disposable demo VPC."
  type        = string
  default     = "10.42.0.0/16"

  validation {
    condition     = can(cidrnetmask(var.vpc_cidr)) && endswith(var.vpc_cidr, "/16")
    error_message = "vpc_cidr must be a valid IPv4 /16 CIDR block (e.g. 10.42.0.0/16)."
  }
}

variable "availability_zones" {
  description = "Exactly two eu-west-1 Availability Zones (minimum required by ALB and RDS DB Subnet Groups)."
  type        = list(string)
  default     = ["eu-west-1a", "eu-west-1b"]

  validation {
    condition = (
      length(var.availability_zones) == 2 &&
      length(distinct(var.availability_zones)) == 2 &&
      alltrue([for az in var.availability_zones : can(regex("^eu-west-1[a-z]$", az))])
    )
    error_message = "availability_zones must contain exactly 2 distinct eu-west-1 Availability Zones."
  }
}

variable "alb_ingress_cidrs" {
  description = "IPv4 CIDRs permitted to reach the public ALB on ports 443 and 80 (narrow to operator /32 during live demos if desired)."
  type        = list(string)
  default     = ["0.0.0.0/0"]

  validation {
    condition     = length(var.alb_ingress_cidrs) > 0 && alltrue([for c in var.alb_ingress_cidrs : can(cidrnetmask(c))])
    error_message = "alb_ingress_cidrs must be a non-empty list of valid IPv4 CIDR blocks."
  }
}

variable "cloudmap_namespace" {
  description = "Private DNS namespace registered in AWS Cloud Map for internal ECS service discovery (ADR-0026)."
  type        = string
  default     = "energyops.internal"

  validation {
    condition     = can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$", var.cloudmap_namespace))
    error_message = "cloudmap_namespace must be a valid lowercase DNS name without a trailing dot."
  }
}

variable "console_domain_name" {
  description = "Optional public console hostname from persistent state (null disables HTTPS listener and Route 53 alias records)."
  type        = string
  default     = null
}

variable "auth_domain_name" {
  description = "Optional public Keycloak hostname from persistent state (routed via ALB Host header when HTTPS is enabled)."
  type        = string
  default     = null
}

variable "hosted_zone_id" {
  description = "Optional Route 53 hosted zone ID from persistent state (null disables public Route 53 alias records)."
  type        = string
  default     = null
}

variable "acm_certificate_arn" {
  description = "Optional validated ACM certificate ARN from persistent state (null disables ALB :443 HTTPS listener)."
  type        = string
  default     = null
}
