# VPC topology per ADR-0026:
# - No NAT Gateway: Fargate tasks run in public subnets (public IP assigned per ECS task, zero
#   public inbound SG rules) so core-api can reach Met Éireann, Open-Meteo, SES SMTP, and AWS APIs.
# - RDS PostgreSQL 17 runs strictly in private subnets (no internet route, no public IP).
# - Free S3 Gateway VPC Endpoint is attached to BOTH public and private route tables.

locals {
  public_subnet_cidrs          = [cidrsubnet(var.vpc_cidr, 8, 0), cidrsubnet(var.vpc_cidr, 8, 1)]
  private_subnet_cidrs         = [cidrsubnet(var.vpc_cidr, 8, 10), cidrsubnet(var.vpc_cidr, 8, 11)]
  vpc_dns_resolver_ip          = cidrhost(var.vpc_cidr, 2)
  effective_availability_zones = var.availability_zones != null ? var.availability_zones : ["${var.aws_region}a", "${var.aws_region}b"]

  az_index_map = {
    for idx, az in local.effective_availability_zones : tostring(idx) => {
      index = idx
      az    = az
    }
  }
}

resource "aws_vpc" "main" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = {
    Name = "${var.name_prefix}-vpc"
  }
}

# Lock down the VPC default security group (no ingress, no egress) per AWS security best practices.
resource "aws_default_security_group" "default" {
  vpc_id = aws_vpc.main.id

  tags = {
    Name = "${var.name_prefix}-default-sg-unused"
  }
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id

  tags = {
    Name = "${var.name_prefix}-igw"
  }
}

resource "aws_subnet" "public" {
  for_each = local.az_index_map

  vpc_id                  = aws_vpc.main.id
  availability_zone       = each.value.az
  cidr_block              = local.public_subnet_cidrs[each.value.index]
  map_public_ip_on_launch = false # ECS Fargate explicitly sets assign_public_ip only on tasks that need it.

  tags = {
    Name = "${var.name_prefix}-public-${each.value.az}"
    Tier = "public"
  }
}

resource "aws_subnet" "private" {
  for_each = local.az_index_map

  vpc_id                  = aws_vpc.main.id
  availability_zone       = each.value.az
  cidr_block              = local.private_subnet_cidrs[each.value.index]
  map_public_ip_on_launch = false

  tags = {
    Name = "${var.name_prefix}-private-${each.value.az}"
    Tier = "private"
  }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id

  tags = {
    Name = "${var.name_prefix}-public-rt"
    Tier = "public"
  }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.main.id
}

resource "aws_route_table_association" "public" {
  for_each = aws_subnet.public

  subnet_id      = each.value.id
  route_table_id = aws_route_table.public.id
}

# Private route table intentionally has NO 0.0.0.0/0 route (no NAT Gateway, no IGW).
resource "aws_route_table" "private" {
  vpc_id = aws_vpc.main.id

  tags = {
    Name = "${var.name_prefix}-private-rt"
    Tier = "private"
  }
}

resource "aws_route_table_association" "private" {
  for_each = aws_subnet.private

  subnet_id      = each.value.id
  route_table_id = aws_route_table.private.id
}

# Free S3 Gateway Endpoint attached to BOTH route tables so public-subnet Fargate tasks
# (ECR layers, extracts, results, PDF reports) and private-subnet workloads reach S3
# over the eu-west-1 private backbone at US$0.
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.${var.aws_region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.public.id, aws_route_table.private.id]

  tags = {
    Name = "${var.name_prefix}-s3-gateway-endpoint"
  }
}
