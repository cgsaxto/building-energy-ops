# ADR-0011: AWS eu-west-1, ECS Fargate and Terraform

**Status:** Accepted (networking amended by [ADR-0026](0026-aws-network-without-nat.md)) · **Date:** 2026-11-08

## Context
A live demo is valuable for the portfolio. AWS is frequently requested in Irish job ads (an informal observation), and its Ireland region
(`eu-west-1`) keeps data in the EU. Cost must be small and predictable on a personal account.

## Decision
- **Region:** `eu-west-1` only.
- **Compute:** ECS Fargate for `core-api`, `analytics` and Keycloak behind one ALB with ACM TLS.
  `analytics` can scale to 0–1 tasks based on queue depth, since it only works a few minutes per day.
- **Data:** RDS PostgreSQL 17 (`db.t4g.micro`, single-AZ, 7-day backups), S3 (SSE-KMS, Block Public
  Access), SQS + DLQs, SES (sandbox, verified recipients).
- **Scheduling:** in-app `@Scheduled` + ShedLock, not EventBridge, so local and cloud behave identically.
- **IaC:** Terraform, remote state in S3 with native lockfile; modules `network`, `data`, `services`,
  `observability`. CI runs `terraform plan`; **`apply`/`destroy` are run manually by the repo owner**.
- **Cost guardrails:** AWS Budgets alarm; no NAT Gateway (VPC endpoints for S3/SQS/ECR); documented
  teardown.

## Consequences
- The project shows a realistic topology with data residency.
- Single-AZ is a documented trade-off for a demo.

## Alternatives considered
- **EKS:** too much for three containers.
- **Lambda for analytics:** feasible (short jobs), but container parity with local dev is simpler on Fargate.
  It's a possible later optimisation.
- **Azure/GCP:** present in Ireland, but AWS chosen for the reason above.
