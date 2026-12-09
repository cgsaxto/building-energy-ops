variable "name_prefix" {
  description = "Short lowercase prefix for disposable demo network resources (kept <= 23 chars to respect AWS 32-char ALB/TG name limits)."
  type        = string

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,22}$", var.name_prefix))
    error_message = "name_prefix must be 2-23 lowercase letters, digits, or hyphens starting with a letter."
  }
}

variable "aws_region" {
  description = "AWS EU region allowlisted per ADR-0011, ADR-0026, and ADR-0027 (eu-west-1 or eu-south-2)."
  type        = string
  default     = "eu-west-1"

  validation {
    condition     = contains(["eu-west-1", "eu-south-2"], var.aws_region)
    error_message = "ADR-0011 and ADR-0027 restrict AWS deployments to EU allowlisted regions: eu-west-1 (Ireland) or eu-south-2 (Spain / Aragon)."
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
  description = "Exactly two Availability Zones within var.aws_region (minimum required by ALB and RDS DB Subnet Groups). When null, defaults to [<aws_region>a, <aws_region>b]."
  type        = list(string)
  default     = null

  validation {
    condition = (
      var.availability_zones == null || (
        length(var.availability_zones) == 2 &&
        length(distinct(var.availability_zones)) == 2 &&
        alltrue([for az in var.availability_zones : can(regex("^${var.aws_region}[a-z]$", az))])
      )
    )
    error_message = "availability_zones must be null or contain exactly 2 distinct Availability Zones within var.aws_region."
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
