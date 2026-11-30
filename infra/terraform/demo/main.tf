# Disposable zero-cost AWS Resource Group indexing every resource tagged with this demo
# stack. Useful for verifying zero leftover billable resources after `terraform destroy`,
# and intentionally has NO prevent_destroy lifecycle block.
#
# Upcoming ADR-0011 modules will be wired into this root module while consuming the
# read-only outputs in remote_state.tf:
#   - modules/network       (Step 2: VPC, subnets, Cloud Map private DNS, ALB, SGs)
#   - modules/data          (Step 3: RDS PostgreSQL 17, S3 buckets, SQS queues, Secrets)
#   - modules/services      (Step 4: ECS Fargate tasks, worker scale-from-0)
#   - modules/observability (Step 5: CloudWatch Logs/Alarms, ADOT OTLP tracing)
resource "aws_resourcegroups_group" "demo" {
  name        = "${var.project_name}-${var.environment}"
  description = "Disposable ${var.environment} stack resources for ${var.project_name} (safe to destroy without affecting persistent shared resources)."

  resource_query {
    type = "TAG_FILTERS_1_0"
    query = jsonencode({
      ResourceTypeFilters = ["AWS::AllSupported"]
      TagFilters = [
        {
          Key    = "Project"
          Values = [var.project_name]
        },
        {
          Key    = "Stack"
          Values = ["demo"]
        },
        {
          Key    = "Environment"
          Values = [var.environment]
        },
        {
          Key    = "Disposable"
          Values = ["true"]
        }
      ]
    })
  }
}
