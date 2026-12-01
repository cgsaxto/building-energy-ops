# Private RDS PostgreSQL 17 instance (ADR-0008, ADR-0011, ADR-0026).
# - Runs strictly in private subnets (publicly_accessible = false) with KMS storage encryption.
# - rds.force_ssl = 1 enforces TLS server-side; ca_cert_identifier pins the RDS CA bundle for
#   client-side certificate verification (sslmode=verify-full; Step 4 bundles the CA cert in images).
# - manage_master_user_password = true keeps the master password out of Terraform state and inside
#   an RDS-managed Secrets Manager secret encrypted with the shared KMS key.

resource "aws_db_subnet_group" "main" {
  name        = "${var.name_prefix}-rds-subnets"
  description = "Private subnets for ${var.name_prefix} RDS PostgreSQL 17"
  subnet_ids  = var.private_subnet_ids
}

resource "aws_db_parameter_group" "postgres17" {
  name        = "${var.name_prefix}-pg17"
  family      = "postgres17"
  description = "PostgreSQL 17 parameters enforcing TLS (rds.force_ssl = 1)"

  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }
}

resource "aws_db_instance" "main" {
  identifier                    = "${var.name_prefix}-postgres"
  engine                        = "postgres"
  engine_version                = var.rds_engine_version
  instance_class                = var.rds_instance_class
  allocated_storage             = var.rds_allocated_storage_gb
  storage_type                  = "gp3"
  storage_encrypted             = true
  kms_key_id                    = var.kms_key_arn
  db_name                       = "energyops"
  username                      = "energyops_master"
  manage_master_user_password   = true
  master_user_secret_kms_key_id = var.kms_key_arn
  db_subnet_group_name          = aws_db_subnet_group.main.name
  vpc_security_group_ids        = [var.rds_security_group_id]
  parameter_group_name          = aws_db_parameter_group.postgres17.name
  ca_cert_identifier            = var.rds_ca_cert_identifier
  publicly_accessible           = false
  multi_az                      = false
  backup_retention_period       = var.rds_backup_retention_days
  copy_tags_to_snapshot         = true
  auto_minor_version_upgrade    = true
  deletion_protection           = false
  skip_final_snapshot           = true
}
