# ADR-0011: AWS eu-west-1, ECS Fargate and Terraform

**Status:** Accepted (amended in Phase 7e: networking by [ADR-0026](0026-aws-network-without-nat.md); service topology, deploy-and-destroy lifecycle, and OIDC CI below) · **Date:** 2026-11-08 (amended 2026-12-03)

## Context
A reproducible cloud deployment is needed to validate the platform's end-to-end infrastructure beyond local Docker Compose. AWS provides mature managed primitives (ECS Fargate, RDS PostgreSQL, KMS, SQS, OIDC) with EU data residency in `eu-west-1` (later extended to `eu-south-2` in [ADR-0027](0027-eu-smart-grid-and-region-portability.md)), while keeping personal account costs small and predictable.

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

## Amendments (Phase 7e — 2026-12)
Implementing the Terraform stacks surfaced three architectural refinements over the initial sketch above:

- **Networking (amended by [ADR-0026](0026-aws-network-without-nat.md)):** Six Interface VPC Endpoints across 2 AZs
  would cost ~US$96/month (more than 2× a single-AZ NAT Gateway) and still block outbound HTTPS weather imports
  from Met Éireann and Open-Meteo. ECS Fargate tasks instead run in two public subnets with zero external
  Security Group ingress rules, RDS PostgreSQL 17 stays strictly in two private subnets (`publicly_accessible = false`,
  zero egress, `rds.force_ssl = 1`), a free S3 Gateway Endpoint serves both route tables so S3 traffic never leaves
  `eu-west-1`, and AWS Cloud Map (`energyops.internal`) handles internal DNS for `web → core-api` and
  `core-api → keycloak`.
- **No `analytics` HTTP service in AWS (4 ECS services + 1 one-off task):** Because `core-api` talks to analytics
  exclusively over SQS + S3 ([ADR-0005](0005-transactional-outbox-and-sqs.md)) and never calls the FastAPI HTTP
  endpoint, AWS deploys only `web` (nginx console + `/api/` proxy), `core-api`, `keycloak` (`start --optimized --import-realm`,
  ALB host/path allowlist exposing only `/realms/energyops/*` and `/resources/*` and returning `404` for `/admin`
  and `/realms/master`), and `analytics-worker` (queue-driven worker only, no HTTP server), plus the one-off
  `db-init` task definition. All five images target Fargate `LINUX/ARM64` with immutable commit-SHA tags in ECR.
  `analytics-worker` scales `0 ↔ 1` via Application Auto Scaling `StepScaling` (`ExactCapacity`), scaling out on
  1 minute of visible messages `>= 1` (`notBreaching`), scaling in after 15 minutes of `visible + inflight == 0`
  (no `FILL`, `notBreaching`), and draining in-flight work cleanly on `SIGTERM` (`stopTimeout = 120` s).
- **Deploy-and-destroy two-stack lifecycle:** Scaling ECS tasks to `0` still leaves ALB (~US$24/mo), RDS (~US$16/mo),
  and Public IPv4 charges running. Terraform is therefore split into two isolated S3 remote states
  (`encrypt = true`, `use_lockfile = true`, KMS + TLS-only bucket policy):
  1. `infra/terraform/persistent` (`persistent/terraform.tfstate`, ~US$1.26–1.76/mo): shared KMS CMK, state bucket,
     five immutable ECR repositories, optional Route 53/ACM/SES (`domain_name = null` by default), AWS Budgets,
     GitHub OIDC read-only plan role, and account-level X-Ray Transaction Search — protected by `prevent_destroy = true`.
  2. `infra/terraform/demo` (`demo/terraform.tfstate`, ~US$0.69 per 4-hour demo): modules `network`, `data`,
     `services`, and `observability`, zero `prevent_destroy` blocks, Option A empty KMS Secrets Manager containers
     (zero secret values in Terraform state), and Resource Group `energyops-demo` (`Stack=demo`, `Disposable=true`).
     Always run `terraform destroy` inside `infra/terraform/demo` immediately after a demo or live 🧪 test
     ([AWS deployment & teardown runbook](../aws-deployment.md)).
- **CI, security scanning, and OIDC plan isolation:** Every PR touching Terraform or ADOT configs runs
  `terraform fmt -check`, state-isolation verification, `validate`, `tflint`, Trivy `0.77.0`
  (`--severity HIGH,CRITICAL --exit-code 1` with path-scoped ADR waivers), `terraform test` (`mock_provider "aws"`),
  offline IAM policy semantics checks, and ADOT container config validation. Read-only `terraform plan` is isolated
  in `.github/workflows/terraform-plan.yml` (GitHub Environment `terraform-plan`, trusted branches only, explicit
  IAM denies on non-state S3 object reads and Secrets Manager values, no `.tfplan` artifact uploads, and never
  `apply`/`destroy`).

## Consequences
- The project shows a realistic topology with data residency and reproducible zero-spend CI checks.
- Single-AZ RDS and public-subnet Fargate tasks with deny-by-default SGs are documented demo cost trade-offs
  ([ADR-0026](0026-aws-network-without-nat.md)).
- Operating the live demo on demand (deploy → verify/demo → `terraform destroy`) bounds personal AWS spend to
  ~US$1.26–1.76/month idle plus ~US$0.69 per 4-hour live session.

## Alternatives considered
- **EKS:** too much for four small Fargate services.
- **Lambda for analytics:** feasible (short jobs), but container parity with local dev is simpler on Fargate.
  It's a possible later optimisation.
- **Deploying the `analytics` FastAPI HTTP service alongside `analytics-worker`:** unnecessary cost and attack
  surface because `core-api` never invokes it; it remains available locally in Compose for interactive debugging.
- **Keeping `demo` running with ECS tasks scaled to 0:** still incurs ~US$58+/month for ALB, RDS, and IPv4s;
  destroying the isolated `demo` stack avoids idle billing completely.
- **Azure/GCP:** viable EU-region alternatives; AWS was chosen for native parity with the SQS/S3 messaging and storage primitives designed in ADR-0005.
