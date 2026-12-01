# ADR-0026: AWS network topology without NAT — public-subnet Fargate with zero public ingress, private RDS, S3 Gateway Endpoint and Cloud Map DNS

**Status:** Accepted · **Date:** 2026-12-01 · **Partially supersedes:** [ADR-0011](0011-aws-eu-west-1-terraform.md) (networking and VPC endpoints) · **Builds on:** [ADR-0018](0018-weather-sources.md) (weather sources), [ADR-0023](0023-console-stack.md) (console stack), [ADR-0025](0025-observability.md) (observability)

## Context
[ADR-0011](0011-aws-eu-west-1-terraform.md) sketched an `eu-west-1` network with "no NAT Gateway (VPC endpoints for S3/SQS/ECR)" to keep personal-account demo costs small and predictable. Detailed pricing and integration analysis ahead of implementing `infra/terraform/demo/modules/network` revealed two concrete problems with that initial sketch:

1. **Functional blocker — outbound internet feeds.** `core-api` must reach external HTTPS endpoints for hourly weather imports ([ADR-0018](0018-weather-sources.md): `https://clidata.met.ie/...` and `https://historical-forecast-api.open-meteo.com/...`) and outbound SMTP STARTTLS (`TCP 587`) to Amazon SES (`JavaMailSender` in `application.yml`). AWS Interface VPC Endpoints only reach AWS service APIs and cannot route outbound traffic to Met Éireann or Open-Meteo.
2. **Cost inversion — Interface VPC Endpoints cost more than a NAT Gateway.** In `eu-west-1`, six Interface VPC Endpoints across two Availability Zones (`ecr.api`, `ecr.dkr`, `sqs`, `logs`, `secretsmanager`, and `monitoring`/OTLP) require 12 ENIs at ~US$0.011/hr each (~US$96/month, or ~US$104/month including ALB public IPv4s) — more than **2× a single-AZ NAT Gateway** (~US$47/month including EIP and ALB IPv4s) and **5× public-subnet Fargate ENIs** (~US$18/month including ALB IPv4s).

At the same time, two service-level requirements must hold strictly in AWS:
- The nginx console proxies `/api/` to `core-api` using dynamic per-request DNS resolution (`web/nginx.conf.template`), while `core-api` stays internal (not mounted on the ALB) and fetches Keycloak's JWKS directly over the internal network (`OIDC_JWK_SET_URI` separate from the public `OIDC_ISSUER`).
- Observability ports — `8081` (`core-api` Actuator), `9100` (`analytics-worker` Prometheus), and `4318` (ADOT OTLP/HTTP sidecar) — must have **zero** external or cross-task inbound exposure ([ADR-0025](0025-observability.md)).

## Decision
This ADR amends the networking and egress section of [ADR-0011](0011-aws-eu-west-1-terraform.md) while keeping `eu-west-1`, ECS Fargate, RDS PostgreSQL 17, Terraform two-stack state isolation, and AWS Budgets unchanged.

- **VPC layout (2 AZs, no NAT Gateway):**
  - Single `/16` VPC in `eu-west-1` with `enable_dns_support = true` and `enable_dns_hostnames = true`.
  - Two public subnets and two private subnets across two AZs (the minimum required by ALB and RDS DB Subnet Groups, even when RDS runs Single-AZ).
  - **ECS Fargate tasks run in the public subnets with assigned public IPv4 addresses** so they can pull ECR images, call AWS APIs (SQS, CloudWatch Logs/OTLP, Secrets Manager), import weather over HTTPS from Met Éireann and Open-Meteo, and send email via SES SMTP — **with zero external inbound Security Group rules**.
  - **RDS PostgreSQL 17 runs strictly in the private subnets** (`publicly_accessible = false`) with no internet route and zero egress rules.
- **Free S3 Gateway VPC Endpoint:**
  - Provision a `Gateway` VPC endpoint for `com.amazonaws.eu-west-1.s3` and associate it with **both** the public and private route tables so Fargate tasks (in public subnets) reach S3 (ECR image layers, meter drop bucket, analysis extracts/results, and PDF verification reports) over the AWS private backbone at US$0 without leaving `eu-west-1`.
- **Service discovery via AWS Cloud Map private DNS (not ECS Service Connect):**
  - Create a private DNS namespace (`energyops.internal`) with A-record service discovery for `core-api` (`core-api.energyops.internal`) and `keycloak` (`keycloak.energyops.internal`).
  - ECS Service Connect is not used because it does not create a Route 53 private hosted zone that nginx's `resolver` can query directly.
  - `modules/network` exports `vpc_dns_resolver_ip = cidrhost(aws_vpc.main.cidr_block, 2)` alongside `169.254.169.253` so Step 4 can fall back cleanly if `169.254.169.253` is unreachable from Fargate (🧪).
- **Strict least-privilege Security Group matrix (explicit ingress and egress rules):**

  | Source | Destination | Protocol / Port | Purpose |
  |---|---|---|---|
  | External (`alb_ingress_cidrs`, default `0.0.0.0/0`, optionally operator `/32`) | `alb` | TCP `443`, TCP `80` | HTTPS ingress; `:80` redirects only (or `503` when `domain_name = null`) |
  | `alb` | `web` | TCP `80` | Staff console SPA, `/healthz`, and `/api/` reverse proxy |
  | `alb` | `keycloak` | TCP `8080`, TCP `9000` | OIDC traffic (`8080`) and Keycloak 26 management health checks (`9000`, `/health/ready`) |
  | `web` | `core-api` | TCP `8080` | Proxied `/api/` requests via `core-api.energyops.internal` |
  | `core-api` | `keycloak` | TCP `8080` | Internal JWKS fetch (`OIDC_JWK_SET_URI`) without ALB hairpinning |
  | `core-api`, `keycloak`, `db-init` task | `rds` | TCP `5432` | Application, Flyway, Keycloak, and non-superuser RDS role bootstrap connections |
  | `demo-runner` task | `core-api`, `keycloak` | TCP `8080` | Ephemeral one-off demo replay (`make demo` / `make demo-check`) |

  - **Zero-ingress Security Groups:** `analytics-worker`, `db-init`, and `demo-runner` have **no inbound rules at all**.
  - **Zero-egress Security Group:** `rds` has **no outbound rules at all** (stateful SGs allow return traffic).
  - **Scoped egress:** `alb` egress is restricted strictly to `web:80` and `keycloak:8080/9000`. Fargate task egress is restricted to the required internal SG targets above plus VPC DNS (`TCP/UDP 53`), `TCP 443` (AWS APIs, S3 Gateway Endpoint, and weather HTTPS feeds), and — on `core-api` only — `TCP 587` (Amazon SES STARTTLS SMTP).
  - **Observability port isolation invariant:** Ports `8081` (`core-api` Actuator), `9100` (`analytics-worker` Prometheus), and `4318` (ADOT OTLP/HTTP receiver) have **zero** external or cross-task Security Group ingress rules. Each task scrapes/exports over task-local loopback (`127.0.0.1` within Fargate `awsvpc`), reinforced by `MANAGEMENT_SERVER_ADDRESS=127.0.0.1` on `core-api` (🧪).
- **ALB routing and zero-domain / US$0 posture (`domain_name = null`):**
  - When `infra/terraform/persistent` provides `domain_name`, `hosted_zone_id`, and `acm_certificate_arn` (`public_dns_enabled == true`): create the `:443` HTTPS listener (`ELBSecurityPolicy-TLS13-1-2-Res-2021-06`) routing `auth_domain_name` via Host-header rule to the Keycloak target group and `domain_name` (default action) to the `web` target group; `:80` performs a permanent `301` redirect to HTTPS; Route 53 Alias records point both hostnames to the ALB.
  - When `domain_name = null` (`public_dns_enabled == false`, the default US$0 configuration): skip the `:443` listener and Route 53 records, and configure `:80` to return a `503` fixed response so plaintext HTTP authentication is never exposed.

## Alternatives considered
- **Six Interface VPC Endpoints across 2 AZs (ADR-0011 original sketch).** Costs ~US$104/month in egress/IPv4 fees (~US$199/month total demo stack) and still cannot reach Met Éireann or Open-Meteo for weather imports.
- **Private-subnet Fargate + 1 Single-AZ NAT Gateway.** Costs ~US$47/month in egress/IPv4 fees (~US$143/month total; ~US$0.84 vs ~US$0.68 per 4-hour demo) while supporting Met Éireann and Open-Meteo. A clean, localised production hardening upgrade if an organisation requires static egress IPs or prohibits public ENIs on compute tasks, at ~US$29/month extra steady-state cost.
- **ECS Service Connect instead of Cloud Map DNS.** Adds an Envoy proxy sidecar to every task (extra Fargate memory/CPU) and does not populate Route 53 private DNS records that nginx's `resolver` queries.
- **Single-domain path routing (`/auth`) for Keycloak.** Requires overriding Keycloak 26's default root path (`KC_HTTP_RELATIVE_PATH`) and merges console and identity-provider origins in the nginx CSP (`web/nginx.conf.template`), diverging from local Compose and `infra/aws/keycloak/realm-energyops.json`. Host-header routing (`auth_domain_name` vs `domain_name`) keeps origins cleanly separated.

## Consequences
- **Explicit security trade-off (documented for portfolio transparency).** Assigning public IPv4 addresses to Fargate task ENIs relies on stateful AWS Security Groups (deny-by-default ingress, statically and negatively tested in Terraform) rather than subnet-level network isolation. RDS never receives a public IP and remains strictly in private subnets. Migrating Fargate tasks into private subnets behind a NAT Gateway later is confined to `modules/network` and `assign_public_ip = false`.
- **Cost control.** Drops full-month demo cost from ~US$199/month (Interface Endpoints) or ~US$143/month (NAT Gateway) to ~US$114/month (~US$0.68 per 4-hour live demo), documented in [`infra/terraform/README.md`](../../infra/terraform/README.md#5-aws-eu-west-1-cost-estimate--network-trade-off-analysis).
- **EU data residency.** All S3 object transfers stay inside `eu-west-1` over the free S3 Gateway Endpoint; the only traffic leaving the VPC for the public internet consists of read-only weather queries to Met Éireann and Open-Meteo (no meter readings or staff PII leave `eu-west-1`).
- **Verification posture.** Automated `terraform validate`, `tflint`, and `terraform test` (`mock_provider "aws"`) verify every allowed SG rule, both `domain_name = null` and `console.example.test`/`auth.example.test` ALB modes, and negatively assert zero ingress rules on ports `8081`, `9100`, and `4318` at **US$0 AWS spend**. Live AWS runtime checks (`169.254.169.253` vs `VPC + 2` DNS resolver, `MANAGEMENT_SERVER_ADDRESS=127.0.0.1`) remain marked **🧪** until executed on a live account.
