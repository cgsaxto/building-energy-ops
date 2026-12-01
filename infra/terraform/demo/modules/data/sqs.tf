# SQS work queues and dead-letter queues (ADR-0005, infra/compose/sqs/elasticmq.conf).
# - SSE-SQS encryption (sqs_managed_sse_enabled = true; zero extra KMS request cost).
# - DLQ names strictly follow <queue>-dlq as queried by core-api AnalysisMetrics.java.
# - Visibility timeouts: 900 s (analysis-requests) and 60 s (analysis-results); maxReceiveCount = 5.
# - Queue policies deny non-TLS requests (aws:SecureTransport == false, Threat Model T7).

resource "aws_sqs_queue" "analysis_requests_dlq" {
  name                      = "${var.request_queue_name}-dlq"
  sqs_managed_sse_enabled   = true
  message_retention_seconds = 1209600 # 14 days
}

resource "aws_sqs_queue" "analysis_requests" {
  name                       = var.request_queue_name
  visibility_timeout_seconds = 900
  sqs_managed_sse_enabled    = true
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.analysis_requests_dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "analysis_requests_dlq" {
  queue_url = aws_sqs_queue.analysis_requests_dlq.id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.analysis_requests.arn]
  })
}

resource "aws_sqs_queue" "analysis_results_dlq" {
  name                      = "${var.result_queue_name}-dlq"
  sqs_managed_sse_enabled   = true
  message_retention_seconds = 1209600 # 14 days
}

resource "aws_sqs_queue" "analysis_results" {
  name                       = var.result_queue_name
  visibility_timeout_seconds = 60
  sqs_managed_sse_enabled    = true
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.analysis_results_dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "analysis_results_dlq" {
  queue_url = aws_sqs_queue.analysis_results_dlq.id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.analysis_results.arn]
  })
}

locals {
  all_queues = {
    analysis_requests     = aws_sqs_queue.analysis_requests
    analysis_requests_dlq = aws_sqs_queue.analysis_requests_dlq
    analysis_results      = aws_sqs_queue.analysis_results
    analysis_results_dlq  = aws_sqs_queue.analysis_results_dlq
  }
}

resource "aws_sqs_queue_policy" "deny_insecure_transport" {
  for_each = local.all_queues

  queue_url = each.value.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "DenyInsecureTransport"
        Effect    = "Deny"
        Principal = "*"
        Action    = "sqs:*"
        Resource  = each.value.arn
        Condition = {
          Bool = {
            "aws:SecureTransport" = "false"
          }
        }
      }
    ]
  })
}
