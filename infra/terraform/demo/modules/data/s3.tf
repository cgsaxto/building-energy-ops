# Disposable application S3 bucket for meter-drop/, raw-archive/, jobs/, and reports/
# (ADR-0005, ADR-0009, ADR-0024, Threat Model T7).
#
# - Versioning enabled so PutObject cannot silently destroy prior report PDF versions.
# - SSE-KMS using the shared persistent CMK with S3 Bucket Key enabled (~99% fewer KMS calls).
# - Block Public Access + BucketOwnerEnforced + bucket policy denying non-TLS requests.
# - force_destroy = true because this bucket belongs to the disposable demo stack (a production
#   deployment would set force_destroy = false, prevent_destroy = true, and Object Lock on reports/).

data "aws_caller_identity" "current" {}

locals {
  app_bucket_name = coalesce(
    var.app_bucket_name,
    "${var.name_prefix}-data-${data.aws_caller_identity.current.account_id}-${var.aws_region}"
  )

  app_bucket_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "DenyInsecureTransport"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:*"
        Resource = [
          aws_s3_bucket.app.arn,
          "${aws_s3_bucket.app.arn}/*",
        ]
        Condition = {
          Bool = {
            "aws:SecureTransport" = "false"
          }
        }
      }
    ]
  })
}

resource "aws_s3_bucket" "app" {
  bucket        = local.app_bucket_name
  force_destroy = true
}

resource "aws_s3_bucket_ownership_controls" "app" {
  bucket = aws_s3_bucket.app.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_public_access_block" "app" {
  bucket = aws_s3_bucket.app.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_versioning" "app" {
  bucket = aws_s3_bucket.app.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "app" {
  bucket = aws_s3_bucket.app.id

  rule {
    bucket_key_enabled = true

    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.kms_key_arn
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "app" {
  bucket = aws_s3_bucket.app.id

  rule {
    id     = "cleanup-multipart-and-old-versions"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }

    noncurrent_version_expiration {
      noncurrent_days = 90
    }
  }
}

resource "aws_s3_bucket_policy" "app" {
  bucket = aws_s3_bucket.app.id
  policy = local.app_bucket_policy

  depends_on = [aws_s3_bucket_public_access_block.app]
}
