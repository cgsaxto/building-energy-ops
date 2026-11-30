terraform {
  # Terraform >= 1.10 is required for native S3 state locking (use_lockfile = true, ADR-0011).
  required_version = ">= 1.10.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }

  # Separate remote-state key from persistent/terraform.tfstate so `terraform destroy`
  # on the demo stack can never affect shared resources. Supply bucket and region via
  # gitignored backend.hcl:
  #   terraform init -backend-config=backend.hcl
  backend "s3" {
    key          = "demo/terraform.tfstate"
    encrypt      = true
    use_lockfile = true
  }
}

provider "aws" {
  region = var.aws_region

  default_tags {
    tags = {
      Project     = var.project_name
      Environment = var.environment
      Stack       = "demo"
      Disposable  = "true"
      ManagedBy   = "terraform"
      Repository  = var.github_repository
    }
  }
}
