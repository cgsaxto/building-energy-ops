# AWS X-Ray / CloudWatch Transaction Search (account+region singleton in eu-west-1).
# Placed in `persistent` (not `demo`) so running `terraform destroy` on the disposable demo stack
# never toggles account-wide trace routing off or conflicts with the AWS-managed `aws/spans` group.
#
# Required for OTLP trace ingestion at https://xray.eu-west-1.amazonaws.com/v1/traces (Step 6).

resource "aws_cloudwatch_log_resource_policy" "xray_transaction_search" {
  count = var.enable_xray_transaction_search ? 1 : 0

  policy_name = "${var.project_name}-xray-transaction-search"
  policy_document = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "TransactionSearchXRayAccess"
        Effect = "Allow"
        Principal = {
          Service = "xray.amazonaws.com"
        }
        Action = "logs:PutLogEvents"
        Resource = [
          "arn:aws:logs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:log-group:aws/spans:*",
          "arn:aws:logs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:log-group:/aws/application-signals/data:*",
        ]
        Condition = {
          StringEquals = {
            "aws:SourceAccount" = data.aws_caller_identity.current.account_id
          }
          ArnLike = {
            "aws:SourceArn" = "arn:aws:xray:${var.aws_region}:${data.aws_caller_identity.current.account_id}:*"
          }
        }
      }
    ]
  })
}

resource "aws_xray_trace_segment_destination" "main" {
  count = var.enable_xray_transaction_search ? 1 : 0

  destination = "CloudWatchLogs"

  depends_on = [aws_cloudwatch_log_resource_policy.xray_transaction_search]
}

resource "aws_xray_indexing_rule" "default" {
  count = var.enable_xray_transaction_search ? 1 : 0

  name = "Default"

  rule {
    probabilistic {
      desired_sampling_percentage = var.xray_indexing_percentage
    }
  }

  depends_on = [aws_xray_trace_segment_destination.main]
}
