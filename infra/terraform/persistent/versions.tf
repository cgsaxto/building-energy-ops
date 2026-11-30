terraform {
  # Terraform >= 1.10 is required for native S3 state locking (use_lockfile = true, ADR-0011).
  required_version = ">= 1.10.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }

  # Bootstrap starts on local state so this stack can create its own S3 state bucket first.
  # Once applied against a real AWS account, copy backend.s3.tf.example -> backend.tf and
  # backend.hcl.example -> backend.hcl, then run:
  #   terraform init -migrate-state -backend-config=backend.hcl
}

provider "aws" {
  region = var.aws_region

  default_tags {
    tags = {
      Project    = var.project_name
      Stack      = "persistent"
      ManagedBy  = "terraform"
      Repository = var.github_repository
    }
  }
}
