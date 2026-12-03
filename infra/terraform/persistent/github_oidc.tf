# Short-lived OIDC federation for GitHub Actions (no long-lived IAM access keys).
# Per ADR-0011, CI only runs `terraform plan`; `apply` and `destroy` are run manually by the repo owner.

resource "aws_iam_openid_connect_provider" "github" {
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
}

locals {
  github_plan_assume_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowGitHubActionsOIDC"
        Effect = "Allow"
        Action = "sts:AssumeRoleWithWebIdentity"
        Principal = {
          Federated = aws_iam_openid_connect_provider.github.arn
        }
        Condition = {
          StringEquals = {
            "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
            "token.actions.githubusercontent.com:sub" = [
              for ref in var.github_oidc_allowed_refs : "repo:${var.github_repository}:${ref}"
            ]
          }
        }
      }
    ]
  })

  # Allow reading state and acquiring/releasing native S3 lockfiles (*.tflock) during `terraform plan`,
  # without granting write access to state files (*.tfstate) or read access to app S3 objects/secrets.
  github_plan_state_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "ListStateBucket"
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.tfstate.arn
      },
      {
        Sid      = "ReadStateObjects"
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${aws_s3_bucket.tfstate.arn}/*"
      },
      {
        Sid    = "ManageNativeS3Lockfiles"
        Effect = "Allow"
        Action = [
          "s3:PutObject",
          "s3:DeleteObject",
        ]
        Resource = "${aws_s3_bucket.tfstate.arn}/*.tflock"
      },
      {
        Sid    = "UseStateBucketKmsKey"
        Effect = "Allow"
        Action = [
          "kms:Decrypt",
          "kms:GenerateDataKey",
        ]
        Resource = aws_kms_key.main.arn
        Condition = {
          StringEquals = {
            "kms:ViaService" = "s3.${var.aws_region}.amazonaws.com"
          }
          StringLike = {
            "kms:EncryptionContext:aws:s3:arn" = [
              aws_s3_bucket.tfstate.arn,
              "${aws_s3_bucket.tfstate.arn}/*",
            ]
          }
        }
      },
      {
        Sid      = "DescribeSharedKmsKey"
        Effect   = "Allow"
        Action   = ["kms:DescribeKey"]
        Resource = aws_kms_key.main.arn
      },
      {
        Sid    = "DenyNonStateS3ObjectReads"
        Effect = "Deny"
        Action = [
          "s3:GetObject",
          "s3:GetObjectVersion",
        ]
        NotResource = "${aws_s3_bucket.tfstate.arn}/*"
      },
      {
        Sid    = "DenySecretAndDbLogReads"
        Effect = "Deny"
        Action = [
          "secretsmanager:GetSecretValue",
          "rds:DownloadDBLogFilePortion",
        ]
        Resource = "*"
      }
    ]
  })
}

resource "aws_iam_role" "github_plan" {
  name                 = "${var.project_name}-github-actions-plan"
  description          = "Read-only Terraform plan role assumed by GitHub Actions via OIDC (ADR-0011)"
  assume_role_policy   = local.github_plan_assume_policy
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "github_plan_state" {
  name   = "terraform-state-plan-lock"
  role   = aws_iam_role.github_plan.id
  policy = local.github_plan_state_policy
}

resource "aws_iam_role_policy_attachment" "github_plan_readonly" {
  role       = aws_iam_role.github_plan.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}
