# AWS Infrastructure (`eu-west-1` / `eu-south-2`) — Terraform

Infrastructure as Code for deploying *Building Energy Ops* to AWS **`eu-west-1` (Ireland, default)** or
**`eu-south-2` (Spain / Aragon)** per
[ADR-0011](../../docs/adr/0011-aws-eu-west-1-terraform.md),
[ADR-0026](../../docs/adr/0026-aws-network-without-nat.md),
[ADR-0027](../../docs/adr/0027-eu-smart-grid-and-region-portability.md), and
[Threat Model T7](../../docs/threat-model.md).

> **Current spend posture: US$0.** No live AWS account has been provisioned, no `terraform apply`
> has been run against real AWS, and no domain has been purchased. All configurations are verified
> automatically at US$0 via `terraform fmt -check`, static state-isolation checks,
> `terraform validate`, `tflint`, Trivy `0.77.0` security scanning, `terraform test`
> (`mock_provider "aws"`), offline IAM policy semantics evaluation (115 checks), and ADOT container
> config validation (both locally via `make test-terraform` and in GitHub Actions CI). Items that
> require a live AWS account are explicitly marked **🧪** in
> [§4 Verification matrix](#4-verification-matrix-us0-automated-vs-live-aws) and tracked in
> [`docs/aws-deployment.md`](../../docs/aws-deployment.md).

---

## 1. Design principles

1. **Strict EU data residency (`eu-west-1` & `eu-south-2` only).** Both root stacks and all four child
   modules enforce `contains(["eu-west-1", "eu-south-2"], var.aws_region)` (default `"eu-west-1"`) plus
   cross-variable AZ and KMS key ARN region consistency via Terraform variable validations
   ([ADR-0011](../../docs/adr/0011-aws-eu-west-1-terraform.md), [ADR-0027](../../docs/adr/0027-eu-smart-grid-and-region-portability.md)),
   tested both positively (`eu-south-2`) and negatively (`us-east-1`, cross-region mismatches) in
   `terraform test`.
2. **Two isolated Terraform states (`persistent` vs `demo`).** Running `terraform destroy` on the
   disposable `demo` stack cannot modify or delete shared resources owned by `persistent`.
3. **Defence in depth for state and storage (Threat Model T7).** The remote-state S3 bucket enforces
   Block Public Access, `BucketOwnerEnforced` ownership, versioning, SSE-KMS (`aws_kms_key.main`
   with automatic annual rotation), and a bucket policy denying any request with
   `aws:SecureTransport == false`. Native S3 state locking (`use_lockfile = true`, Terraform ≥ 1.10)
   removes the legacy DynamoDB lock table.
4. **Zero static IAM access keys.** Operators authenticate with AWS IAM Identity Center (SSO)
   short-lived sessions; GitHub Actions uses OIDC federation scoped strictly to GitHub Environment
   `terraform-plan` with read-only planning permissions (`*.tflock`-only S3 writes, explicit denies
   on non-state S3 objects and Secrets Manager values, and state-bucket-scoped KMS decryption).
5. **On-demand demo economics.** Stopping ECS tasks to `0` still incurs ALB, RDS, and Public IPv4
   charges. The intended operating model is to keep only `persistent` (~US$1.26–1.76/month) and
   `terraform destroy` the entire `demo` stack after each demonstration.

---

## 2. Two-stack architecture & state isolation

```mermaid
flowchart LR
    subgraph S3["Shared S3 State Bucket (KMS + Versioning + use_lockfile = true)"]
        PSTATE["persistent/terraform.tfstate"]
        DSTATE["demo/terraform.tfstate"]
    end

    subgraph PERSISTENT["infra/terraform/persistent (Shared · prevent_destroy = true)"]
        KMS["KMS CMK (rotation on)"]
        ECR["6x ECR repos (immutable, scan-on-push)"]
        DNS["Optional Route 53 + ACM + SES domain"]
        OIDC["GitHub OIDC + ReadOnly plan role"]
        BUDGET["AWS Budgets monthly alerts"]
        XRAY["X-Ray Transaction Search (aws/spans · 100%)"]
    end

    subgraph DEMO["infra/terraform/demo (Disposable · Stack=demo, Disposable=true)"]
        RG["Resource Group: energyops-demo"]
        NET["modules/network (VPC, S3 GW EP, Cloud Map, 8 SGs, ALB)"]
        DATA["modules/data (S3, 4x SQS, RDS PG17, 6 Secrets, Task/Exec IAM + OTLP)"]
        SVC["modules/services (ECS Fargate ARM64, ADOT Sidecars, Worker 0-1 Scaling, db-init & demo-runner TDs, 7 KMS Logs)"]
        OBS["modules/observability (KMS SNS, 4 SQS/DLQ + 3 NFR-05 PromQL Alarms, ImportLag off)"]
    end

    PERSISTENT -- "writes" --> PSTATE
    DEMO -- "writes & destroys" --> DSTATE
    DEMO -. "read-only terraform_remote_state" .-> PSTATE
    DEMO -. "consumes KMS ARN, ECR URLs, optional ACM/DNS" .-> PERSISTENT
```

| Stack | Directory | Remote-state key | Locking & encryption | `prevent_destroy` | Lifecycle |
|---|---|---|---|---|---|
| **Persistent** | [`persistent/`](persistent/) | `persistent/terraform.tfstate` | `encrypt = true`, `use_lockfile = true`, SSE-KMS | Yes (`aws_s3_bucket.tfstate`, `aws_kms_key.main`, `aws_ecr_repository.service`, `aws_route53_zone.public`) | Created once (bootstrapped on local state, then migrated to S3); retained across demos |
| **Demo** | [`demo/`](demo/) | `demo/terraform.tfstate` | `encrypt = true`, `use_lockfile = true`, SSE-KMS | **None** (enforced statically by CI) | Created before a live demo, destroyed immediately afterwards (`terraform destroy`) |

### Static isolation guardrails

[`scripts/check-state-isolation.sh`](scripts/check-state-isolation.sh) runs in both
`make test-terraform` and CI and fails the build if any invariant regresses:

- `persistent/backend.s3.tf.example` uses `persistent/terraform.tfstate` and `demo/versions.tf` uses
  `demo/terraform.tfstate` (strictly distinct keys, both with `encrypt = true` and `use_lockfile = true`).
- `persistent` keeps `prevent_destroy = true` on `state_bucket.tf`, `kms.tf`, `ecr.tf`, and `dns_acm.tf`.
- `demo` contains **zero** `prevent_destroy = true` blocks and declares **zero** persistent-owned
  resource types (`tfstate` bucket, KMS key, ECR repos, Route 53 zone, ACM cert, SES identities,
  GitHub OIDC provider, AWS Budgets, X-Ray Transaction Search singletons).
- `demo` reads `persistent` strictly through `data "terraform_remote_state" "persistent"`, and
  `demo/variables.tf` rejects `persistent_state_key == "demo/terraform.tfstate"`.

---

## 3. Optional public domain (`domain_name = null`)

To keep local development on `localhost` and avoid paying for a domain or Route 53 hosted zone while
validating infrastructure, both `domain_name` and `hosted_zone_id` are optional and default to `null`:

| Configuration in `persistent` | Route 53 hosted zone | ACM TLS cert & DNS validation | SES domain & DKIM | `demo` output `public_dns_enabled` |
|---|---|---|---|---|
| `domain_name = null` *(default)* | Skipped | Skipped | Skipped | `false` |
| `domain_name = "console.example.test"`, `hosted_zone_id = null` | Created (`prevent_destroy = true`) | Created (`auth_domain_name` optional SAN) + DNS records | Created + TXT & 3 DKIM CNAMEs | `true` |
| `domain_name = "console.example.test"`, `hosted_zone_id = "Z..."` | Reused (no duplicate zone) | Created + DNS records in existing zone | Created + TXT & 3 DKIM CNAMEs in existing zone | `true` |

Providing `hosted_zone_id` or `auth_domain_name` while `domain_name = null` is rejected at plan time
by variable validations in [`persistent/variables.tf`](persistent/variables.tf). In `demo`,
`public_dns_enabled` stays `false` unless `domain_name`, `hosted_zone_id`, **and**
`acm_certificate_arn` are all non-null ([`demo/remote_state.tf`](demo/remote_state.tf)).

---

## 4. Verification matrix (US$0 automated vs live AWS)

### Verified automatically at US$0 (local `make test-terraform` + GitHub Actions CI)

| Check | Scope | Evidence / Assertions |
|---|---|---|
| `terraform fmt -check -recursive` | `infra/terraform/**` | Canonical HCL formatting across both stacks and tests |
| `./infra/terraform/scripts/check-state-isolation.sh` | Both stacks | State key separation, `encrypt` + `use_lockfile`, `prevent_destroy` boundaries, zero shared resources in `demo`, Option A zero-secrets-in-state guard (forbids `aws_secretsmanager_secret_version` and `random_password`), read-only `terraform_remote_state` |
| `terraform init -backend=false` & `terraform validate` | `persistent` & `demo` | Schema, provider constraint (`hashicorp/aws` locked to `6.74.0` for `darwin_arm64` + `linux_amd64`), and expression validity |
| `terraform test` ([`persistent.tftest.hcl`](persistent/tests/persistent.tftest.hcl)) | `persistent` (10/10 tests, `command = plan`, `mock_provider "aws"`) | S3 state bucket versioning/KMS/Block Public Access/non-TLS deny policy; KMS rotation & scoped CloudWatch Logs + CloudWatch Alarms SNS (`aws:SourceAccount` + `aws:SourceArn`) policies; 6 immutable scan-on-push KMS ECR repos (`core-api`, `analytics`, `web`, `keycloak`, `db-init`, `demo-runner`); account-level X-Ray Transaction Search (`aws/spans` CloudWatch Logs resource policy, `CloudWatchLogs` segment destination, `Default` 100 % indexing rule); zero DNS/ACM/SES-domain/budget resources when defaults are used; full Route 53 + ACM (`console.example.test` + `auth.example.test`) + SES + Budgets plan; existing `hosted_zone_id` reuse without duplication; OIDC trust policy scoped strictly to `environment:terraform-plan` (forbidding `*` and unscoped `pull_request`), `*.tflock`-only state lock writes, state-bucket-scoped KMS decrypt, and explicit denies on non-state S3 object reads and Secrets Manager values; positive `eu-south-2` (Spain) plan check verifying region-scoped OIDC `kms:ViaService`; negative tests rejecting `us-east-1`, orphan `hosted_zone_id`/`auth_domain_name`, wildcard or unscoped `pull_request` OIDC refs, and out-of-range indexing percentage |
| `terraform test` ([`demo.tftest.hcl`](demo/tests/demo.tftest.hcl)) | `demo` root (8/8 tests, `mock_provider "aws"` + `override_data`) | Full mock **`command = apply` + destroy teardown** with `domain_name = null` (`public_dns_enabled == false`, `alb_https_enabled == false`, 2+2 subnets, 8 tier SGs, Cloud Map URLs, app S3 bucket, 4 SQS queues/names, 6 secret containers, RDS master secret ARN, 6 task/exec role pairs, ECS cluster, 4 ECS services, 6 ARM64 task definitions, 7 KMS log groups incl. `otel-collector` & `demo-runner`, 2 worker scaling alarms, KMS SNS alerts topic, 7 operational alarms, `import_lag_alarm_enabled == false`, shared KMS/ECR read-only wiring, `Stack=demo`/`Disposable=true` Resource Group); full mock `apply` + destroy with `console.example.test` + `auth.example.test` (`alb_https_enabled == true`); full mock `apply` + destroy in **`eu-south-2` (Spain)** verifying derived `eu-south-2a`/`eu-south-2b` subnets, `com.amazonaws.eu-south-2.s3`, SES SMTP host, RDS CA path, and ADOT endpoint substitution; partial-DNS guard when ACM ARN is `null`; negative tests rejecting colliding state key (`demo/terraform.tfstate`), `us-east-1`, mismatched region/AZ combinations, and invalid S3 bucket names |
| `terraform test` ([`network.tftest.hcl`](demo/tests/network.tftest.hcl)) | `demo/modules/network` (8/8 tests, `mock_provider "aws"`) | VPC DNS (`enable_dns_support` + `enable_dns_hostnames`), 2+2 AZ subnets (`map_public_ip_on_launch = false`), zero NAT Gateways, free S3 Gateway Endpoint attached to both public and private route tables, Cloud Map A-record services + `VPC+2` resolver output, exact 10 internal SG-to-SG flows, zero ingress on `analytics-worker`/`db-init`/`demo-runner`, zero egress on `rds`, scoped SES SMTP `587` on `core-api`, **zero ingress rules AND zero ALB target-group/health-check routing on ports `8081`, `9100`, `4318`**, ALB `:80` `503` vs `301` + `:443` TLS 1.3 + `auth.example.test` path allowlist (Priority 10 `/realms/energyops/*` + `/resources/*`, Priority 20 `404` catch-all blocking `/admin` & `/realms/master`) + Route 53 Alias records, operator `/32` CIDR restriction, positive `eu-south-2` AZ & S3 Gateway Endpoint derivation, and negative CIDR/AZ/cross-region validations |
| `terraform test` ([`data.tftest.hcl`](demo/tests/data.tftest.hcl)) | `demo/modules/data` (5/5 tests, `mock_provider "aws"`) | App S3 bucket versioning/Block Public Access/SSE-KMS + Bucket Key/TLS-only policy/`force_destroy`; 4 SQS queues (`analysis-requests` 900 s, `analysis-results` 60 s, `<queue>-dlq`, `maxReceiveCount = 5`, SSE-SQS, TLS-only policies); private RDS PG17 (`db.t4g.micro`, `rds.force_ssl = 1`, `rds-ca-rsa2048-g1`, `manage_master_user_password = true`); 6 KMS-encrypted empty Secrets Manager containers (`recovery_window_in_days = 0`); `jsondecode` verification of `core-api` and `analytics-worker` S3/KMS/SQS + OTLP telemetry (`cloudwatch:PutMetricData`, `xray:PutTraceSegments`, `xray:PutTelemetryRecords`) task policies + per-service execution-role secret isolation; optional operator assumption & negative validations |
| `terraform test` ([`services.tftest.hcl`](demo/tests/services.tftest.hcl)) | `demo/modules/services` (9/9 tests, `mock_provider "aws"`) | 7 KMS-encrypted `/energyops/demo/*` CloudWatch Log Groups (incl. `otel-collector` & `demo-runner`, 7–14 d retention); 6 Fargate `LINUX/ARM64` immutable commit-SHA task definitions (`web`, `core-api`, `keycloak`, `analytics-worker`, one-off `db-init`, one-off `demo-runner`; no analytics HTTP service); non-essential ADOT sidecars (`public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0`, `essential = false`, `memory = 192`, `stopTimeout = 30`, `portMappings = []`, `CMD /healthcheck`) on `core-api` and `analytics-worker` (`memory = 832`, `dependsOn = START`, OTLP traces -> `http://127.0.0.1:4318/v1/traces`); `core-api` public `OIDC_ISSUER` + internal Cloud Map `OIDC_JWK_SET_URI` + `db/demo-aws` Flyway + RDS `verify-full` + SES STARTTLS + ECS JSON logs + `MANAGEMENT_SERVER_ADDRESS=127.0.0.1` + zero `8081` portMapping + zero local AWS endpoints; `keycloak` `start --optimized --import-realm` + `xforwarded` + Secrets Manager injection; `analytics-worker` worker-only + `stopTimeout = 120` + `ENVIRONMENT = demo` + `0 <-> 1` `StepScaling`/`ExactCapacity` (relative bounds `"0"`, scale-out visible `>= 1` for 1 m `notBreaching`, scale-in `m_visible + m_inflight <= 0` for 15 m without `FILL` and `notBreaching`); `demo-runner` VPC-internal `API_URL` + public `KEYCLOAK_URL` + Secrets Manager client secrets (no hardcoded `DEMO_PASSWORD`); conditional ECS Exec SSM policy off by default; positive `eu-south-2` SES/RDS-CA/ADOT endpoint substitution; negative tests rejecting `latest` app/ADOT tags, port `25`, invalid CPU arch, non-zero worker min capacity, and cross-region KMS key ARNs |
| `terraform test` ([`observability.tftest.hcl`](demo/tests/observability.tftest.hcl)) | `demo/modules/observability` (5/5 tests, `mock_provider "aws"`) | KMS-encrypted SNS alerts topic with scoped `cloudwatch.amazonaws.com` `sns:Publish` + `DenyInsecureTransport` (`aws:SecureTransport == false`); `analysis-requests` and `analysis-results` `ApproximateAgeOfOldestMessage > 1800 s` (`notBreaching`); both `analysis-requests-dlq` and `analysis-results-dlq` `>= 1` (`notBreaching`, closing the SQS >3-receive age blind spot for `maxReceiveCount = 5`); 3 NFR-05 PromQL CloudWatch alarms (`AnalysisJobsStuck`, `AnalysisJobsFailing`, `CaseSlaBreached`) over CloudWatch OTLP metrics; zero worker-count or missing-worker alarms; `enable_import_lag_alarm = false` by default (Oct 2026 demo dataset) with opt-in 48 h PromQL alarm & email subscription test + negative validations |
| `python3 ./scripts/test_iam_policy_semantics.py` ([`test_iam_policy_semantics.py`](scripts/test_iam_policy_semantics.py)) | Rendered `modules/data` + `persistent` OIDC IAM/S3/SQS/OTLP policies (115 decision checks) | Evaluates actual Terraform `test_state` & `test_plan` policies with AWS IAM rules (`Explicit Deny > Allow > Implicit Deny`, including `NotResource`), resource-policy TLS enforcement, OTLP telemetry least-privilege (`cloudwatch:PutMetricData`, `xray:PutTraceSegments`/`PutTelemetryRecords` allowed; `DeleteAlarms`/`logs:PutLogEvents` denied on task roles), S3's `404 NoSuchKey` vs `403 AccessDenied` (`s3:ListBucket` without `s3:prefix`) semantics with mutation self-tests, and `github_plan` data-plane denies (`s3:GetObject` on app bucket and `secretsmanager:GetSecretValue` denied even with `ReadOnlyAccess`) |
| `./infra/terraform/scripts/run-trivy.sh` ([`.trivyignore.yaml`](.trivyignore.yaml)) | `persistent` & `demo` (pinned `ghcr.io/aquasecurity/trivy:0.77.0`) | `trivy config --severity HIGH,CRITICAL --exit-code 1` reports 0 unignored findings; only 3 ADR-0011/ADR-0026 network rules (`AVD-AWS-0053`, `AVD-AWS-0054`, `AVD-AWS-0104`) carry path-scoped waivers with explicit justifications |
| `./infra/terraform/scripts/validate-otel-configs.sh` ([`validate-otel-configs.sh`](scripts/validate-otel-configs.sh)) | Pinned ADOT `v0.47.0` + [`infra/aws/otel/`](../aws/otel/README.md) | Boots the real ADOT Collector container (auto-detecting `linux/arm64` / `linux/amd64` in local & CI) with both `core-api.yaml` and `analytics-worker.yaml` via `AOT_CONFIG_CONTENT`, proving `prometheus` + RE2 allowlists, dual `sigv4auth` (`monitoring`/`xray`), dual `otlphttp`, loopback `127.0.0.1:4318`, `/healthcheck` exit `0`, and clean `SIGTERM` shutdown |
| `tflint` ([`.tflint.hcl`](.tflint.hcl)) | `persistent`, `demo`, & child modules | `terraform` recommended preset + `tflint-ruleset-aws v0.50.0` (0 warnings/errors) |
| `uv run pytest` ([`test_worker.py`](../../services/analytics/tests/test_worker.py)) | `analytics-worker` graceful shutdown (114 tests in `CI/analytics`) | Real `SIGTERM` sent mid-job proves `worker.py` finishes writing S3 `results.json`, sending completion, and deleting the request before exiting cleanly without polling a second message (`MaxNumberOfMessages = 1`) |

### Deferred to a live AWS account (🧪 not yet executed)

| Item | Why it requires live AWS | Planned verification |
|---|---|---|
| 🧪 S3 local-to-remote state migration | Requires a real S3 bucket and KMS key | Bootstrap `persistent` locally, migrate via `terraform init -migrate-state -backend-config=backend.hcl`, confirm `.tflock` locking works |
| 🧪 End-to-end `demo` apply & destroy | Requires live AWS APIs | Apply `demo`, inspect `energyops-demo` Resource Group, run `terraform destroy`, verify `persistent` reports `No changes` |
| 🧪 Live Step 3 task-role S3 verification | Requires real AWS IAM STS & S3 enforcement | Populate secrets via [`scripts/populate-demo-secrets.sh`](scripts/populate-demo-secrets.sh) and run [`scripts/verify-step3-iam.sh`](scripts/verify-step3-iam.sh) using the actual `core-api` & `analytics-worker` task roles (report Put/Get 200, report Delete 403 `AccessDenied`, worker missing-key Get 404 `NoSuchKey`) |
| 🧪 Live Step 4 image push, `db-init`, & ECS runtime verification | Requires live ECR, RDS PG17, ALB HTTPS, Cloud Map, and ECS Fargate | Push 6 immutable ARM64 SHA images via [`scripts/build-push-images.sh`](scripts/build-push-images.sh), run staged deploy via [`scripts/deploy-demo-staged.sh`](scripts/deploy-demo-staged.sh), set Keycloak user passwords via [`scripts/keycloak-admin.sh`](scripts/keycloak-admin.sh), and run [`scripts/verify-step4-services.sh`](scripts/verify-step4-services.sh) (auth path allowlist + `/admin` & `/realms/master` 404, public `/actuator/*` non-exposure, zero-restart `core-api` replacement `/api/` self-healing, cross-task `core-api:8081` blocked via ECS Exec, interactive console login & query) |
| 🧪 Live Phase 7f VPC weather import, Brightwater story & 8-item acceptance | Requires live `demo` stack, Met Éireann HTTPS egress, Keycloak ECS Exec, and browser DevTools | Run [`scripts/run-demo-task.sh`](scripts/run-demo-task.sh) `run-story --story brightwater-oct-2026` on a fresh DB, disable `demo-runner`, run [`scripts/verify-step7f-acceptance.sh`](scripts/verify-step7f-acceptance.sh) `--with-infra-checks` (story, RBAC, disposable-account revocation, PDF SHA-256, external security/CSP, IAM, worker `0 -> 1 -> 0`, telemetry), complete manual browser DevTools check (0 errors / 0 CSP violations), and destroy `demo` |
| 🧪 Live Step 5 worker `0 -> 1 -> 0` scaling & 6-hour idle re-test | Requires live SQS, CloudWatch Alarms, and ECS Application Auto Scaling | Run [`scripts/verify-step5-scaling.sh`](scripts/verify-step5-scaling.sh) (empty queue + worker at 0 produces zero alarms; `--observe-cycle` confirms `0 -> 1 -> 0` without interrupting in-flight work; `--check-6h-idle --observe-cycle` after 6+ hours idle confirms PR #6 `AnalysisMetrics` prevents SQS's 6-hour CloudWatch metric sleep) |
| 🧪 Live Step 6 pre-flight OTLP spike & end-to-end telemetry verification | Requires live CloudWatch OTLP (`monitoring.eu-west-1.amazonaws.com/v1/metrics`), PromQL alarms, and X-Ray `aws/spans` | Run [`scripts/spike-step6-telemetry.sh`](scripts/spike-step6-telemetry.sh) before applying `demo` (with `awsemf` fallback documented in [`infra/aws/otel/README.md`](../aws/otel/README.md)), then run [`scripts/verify-step6-telemetry.sh`](scripts/verify-step6-telemetry.sh) (`--fault-test-collector` confirms service stays healthy when `otel-collector` stops; verifies 8-span trace in `aws/spans` and cross-service `traceId` Logs Insights correlation across `core-api` & `analytics-worker`) |
| 🧪 Route 53 / ACM / SES live verification | Requires real public DNS delegation and inbox | Validate ACM issuance, SES domain/DKIM status, verified sender identity, and SES mailbox simulator (`success+<user>@simulator.amazonses.com`) delivery |
| 🧪 GitHub Actions OIDC plan role | Requires real AWS STS federation | Trigger PR plan workflow against `energyops-github-actions-plan` and verify `*.tflock` lock succeeds while `*.tfstate` write is denied |
| 🧪 AWS Budgets alert delivery | Requires AWS Billing & Cost Management | Confirm threshold alert emails fire on budget notifications |
| 🧪 Live AWS runtime nuances | Require live ECS/S3/VPC DNS | Verify `worker.py` `addressing_style="path"` against real `eu-west-1` S3 and nginx Cloud Map DNS resolver (`169.254.169.253` vs `vpc_dns_resolver_ip`) |

---

## 5. AWS `eu-west-1` cost estimate & network trade-off analysis

All estimates use **AWS `eu-west-1` (Ireland) on-demand pricing** and a **730-hour month**
(standard [AWS Pricing Calculator](https://calculator.aws/) convention). Numbers are indicative
pre-deployment planning estimates (excluding VAT and AWS Free Tier credits).

### Persistent stack (monthly idle baseline)

| Component | Configuration | Monthly estimate |
|---|---|---|
| KMS customer-managed key | 1 CMK (`alias/energyops-main`), negligible idle API calls | US$1.00 |
| Route 53 Public Hosted Zone | Optional (`US$0.00` when `domain_name = null`) | US$0.50 *(or US$0.00)* |
| Amazon ECR | 6 repos (`core-api`, `analytics`, `web`, `keycloak`, `db-init`, `demo-runner`), max 5 tagged images each (~2.6 GB @ US$0.10/GB-mo) | ~US$0.26 |
| S3 remote-state bucket | < 1 MB state + versions + lockfiles | < US$0.01 |
| ACM cert, GitHub OIDC, SES sandbox, AWS Budgets (1 budget) | Free tier / no base charge | US$0.00 |
| **Persistent total** | **`domain_name = null` / with Route 53 zone** | **~US$1.26 / ~US$1.76 per month** |

### Demo stack: "4-hour live demo" vs "24×7 full month (730 h)"

#### Base compute, database, ingress & observability (identical across network options)

| Component | AWS Pricing Calculator inputs (`eu-west-1`) | 4 h demo | 730 h / month |
|---|---|---|---|
| Application Load Balancer | 1 ALB (US$0.0252/hr) + 1 LCU (US$0.008/hr) | US$0.13 | US$24.24 |
| RDS PostgreSQL 17 | `db.t4g.micro`, Single-AZ (~US$0.018/hr) + 20 GB gp3 (US$2.53/mo pro-rated) | US$0.09 | US$15.67 |
| ECS Fargate — `core-api` | 0.5 vCPU, 1 GB Linux/x86_64 baseline *(ARM64 default ~20 % lower)* | US$0.10 | US$18.02 |
| ECS Fargate — `keycloak` | 0.5 vCPU, 1 GB Linux/x86_64 baseline *(ARM64 default ~20 % lower)* | US$0.10 | US$18.02 |
| ECS Fargate — `web` (nginx) | 0.25 vCPU, 0.5 GB Linux/x86_64 baseline *(ARM64 default ~20 % lower)* | US$0.05 | US$9.01 |
| ECS Fargate — `analytics-worker` | 0.5 vCPU, 1 GB, **scale-from-0** (~1 h active per 4 h demo; ~15 h/mo) | US$0.03 | US$0.37 |
| Secrets Manager | 7 secrets (6 app + 1 RDS-managed master @ US$0.40/secret-month, pro-rated) | US$0.02 | US$2.80 |
| CloudWatch Logs / Metrics / ADOT OTLP | ~1–2 GB logs/traces, ~10 custom metrics, 5 alarms | ~US$0.05 | ~US$8.00 |
| Cloud Map + SQS + Disposable S3 buckets | Private DNS namespace, 2 queues + 2 DLQs, small object volume | ~US$0.02 | ~US$1.00 |
| **Base demo subtotal (before egress & Public IPv4)** | *(conservative x86_64 baseline; ARM64 saves ~US$9/mo)* | **~US$0.59** | **~US$97.13** |

#### Network egress & Public IPv4 comparison (added to the base subtotal)

> **Key architectural finding (superseding ADR-0011's initial VPC-endpoint sketch):**
> Interface VPC Endpoints in `eu-west-1` cost ~US$0.011/hr per AZ per endpoint. Six endpoints across
> 2 AZs (`ecr.api`, `ecr.dkr`, `sqs`, `logs`, `secretsmanager`, `monitoring`/OTLP) cost **~US$96/month**
> — more than **2× a single-AZ NAT Gateway (~US$39/month)** — and still cannot reach the external
> HTTPS weather feeds (**Met Éireann** and **Open-Meteo**).

| Egress topology *(all include free S3 Gateway Endpoint + 2 ALB Public IPv4s @ US$0.005/hr each)* | Egress + IPv4 (4 h) | Egress + IPv4 (730 h) | **Total 4 h demo** | **Total 730 h / mo** | Reaches Met Éireann / Open-Meteo? |
|---|---|---|---|---|---|
| **Option A (Recommended for demos):** Public-subnet ECS tasks with strictly locked Security Groups (ALB→nginx only; `core-api` internal via Cloud Map; RDS in private subnets) · 5 Public IPv4s total | US$0.10 | US$18.25 | **~US$0.69** | **~US$115.38** | Yes (via IGW) |
| **Option B:** Private-subnet ECS tasks + 1 Single-AZ NAT Gateway (`US$0.048/hr` + 1 NAT EIP + ~1 GB data) | US$0.26 | US$46.99 | **~US$0.85** | **~US$144.12** | Yes (via NAT GW) |
| **Option C:** Private-subnet ECS tasks + 6 Interface VPC Endpoints × 2 AZs (12 ENIs) | US$0.57 | US$103.66 | **~US$1.16** | **~US$200.79** | **No** (weather import blocked) |

> **Billing guardrail reminder:**
> - Scaling ECS tasks to `0` still leaves ALB (~US$24/mo), RDS (~US$16/mo), Public IPv4s, and any NAT/Endpoints accruing charges. **Always run `terraform destroy` inside `infra/terraform/demo` after a demo.**
> - **AWS Budgets only sends email notifications** (50 % / 80 % / 100 % actual + 100 % forecasted); it never automatically terminates resources or caps spend.

---

## 6. Zero-static-credential access model

### Human operators (local CLI — IAM Identity Center)

Never create IAM user long-lived access keys (`AKIA...`). Configure short-lived SSO sessions:

```bash
aws configure sso --profile energyops-admin
aws sso login --profile energyops-admin
export AWS_PROFILE=energyops-admin
aws sts get-caller-identity   # verify assumed SSO role before running Terraform
```

### GitHub Actions CI (`terraform plan` only)

[`persistent/github_oidc.tf`](persistent/github_oidc.tf) provisions the GitHub OIDC identity
provider (`https://token.actions.githubusercontent.com`) and the `energyops-github-actions-plan`
role, consumed exclusively by the standalone [`.github/workflows/terraform-plan.yml`](../../.github/workflows/terraform-plan.yml)
workflow (`ci.yml` never requests `id-token: write`):

- **Strict trusted-branch & Environment scoping:** `token.actions.githubusercontent.com:sub` allows
  only `repo:cgsaxto/building-energy-ops:environment:terraform-plan` (variable validation forbids
  `*` and unscoped `pull_request`). The workflow also restricts runs to `main` pushes,
  `workflow_dispatch`, and same-repository PRs (never fork PRs or `pull_request_target`), and skips
  cleanly at US$0 while `AWS_TERRAFORM_PLAN_ROLE_ARN` / `TF_STATE_BUCKET` are unset.
- **Read-only infrastructure access with data-plane denies:** Attaches AWS managed `ReadOnlyAccess`
  for resource metadata refresh, paired with explicit `Deny` statements blocking `s3:GetObject` /
  `s3:GetObjectVersion` on all non-state buckets, `secretsmanager:GetSecretValue`, and
  `rds:DownloadDBLogFilePortion`.
- **Least-privilege state lock & KMS access:** `s3:ListBucket` + `s3:GetObject` on the state bucket,
  `s3:PutObject`/`s3:DeleteObject` **strictly restricted to `*.tflock` lockfiles** (never `*.tfstate`),
  and `kms:Decrypt`/`kms:GenerateDataKey` scoped via `kms:ViaService` (`s3.<aws_region>.amazonaws.com`, e.g. `s3.eu-west-1.amazonaws.com` or `s3.eu-south-2.amazonaws.com`)
  and `kms:EncryptionContext:aws:s3:arn` to the state bucket.
- **No plan artifact uploads or `apply`:** Runs `terraform plan -no-color -input=false` without
  writing `-out=` files, uploading artifacts, or posting plan output to PR comments.

---

## 7. Local zero-spend verification & toolchain

Pinned tool versions verified locally and in [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml):

| Tool | Version | Purpose |
|---|---|---|
| Terraform | `1.17.2` (`required_version >= 1.10.0`) | Native S3 lockfiles (`use_lockfile = true`), native `terraform test` + `mock_provider` |
| `hashicorp/aws` provider | `6.74.0` (`~> 6.0`) | Locked for `darwin_arm64` + `linux_amd64` in both `.terraform.lock.hcl` files |
| TFLint | `v0.66.0` (`tflint-ruleset-aws v0.50.0`) | Terraform recommended rules + AWS provider-specific static checks |
| Trivy | `0.77.0` (`ghcr.io/aquasecurity/trivy:0.77.0`) | IaC security scanning (`--severity HIGH,CRITICAL --exit-code 1` + `.trivyignore.yaml`) |
| ADOT Collector | `v0.47.0` (`aws-otel-collector:v0.47.0`) | Live container validation of `infra/aws/otel/*.yaml` (`validate-otel-configs.sh`) |
| AWS CLI | `2.x` | IAM Identity Center (`aws sso login`) and post-destroy verification |

Run the US$0 static checks (`make lint` also includes `lint-terraform`) or the complete Terraform
verification suite from the repository root:

```bash
make lint-terraform   # fmt -check, state isolation, validate, tflint, Trivy (included in `make lint`)
make test-terraform   # lint-terraform + terraform test (persistent & demo), 115 IAM checks, ADOT validation
```

---

## 8. Bootstrap, live verification (🧪) & teardown runbook

The complete step-by-step operator handbook — covering SSO authentication, `persistent` bootstrap
and S3 state migration, GitHub Environment `terraform-plan` setup, immutable ARM64 image builds,
`demo` deployment and out-of-band Secrets Manager population, the **🧪 live AWS verification run
log**, and the mandatory post-demo `terraform destroy` zero-leakage audit — lives in
[**`docs/aws-deployment.md`**](../../docs/aws-deployment.md).

Supporting AWS component references:
- Hardened AWS Keycloak realm & `kcadm.sh` user password setup: [`infra/aws/keycloak/README.md`](../aws/keycloak/README.md)
- ADOT Collector sidecar configs & `awsemf` fallback: [`infra/aws/otel/README.md`](../aws/otel/README.md)
- Bundled AWS RDS `eu-west-1` CA certificate for `sslmode=verify-full`: [`infra/aws/certs/rds-eu-west-1-bundle.pem`](../aws/certs/rds-eu-west-1-bundle.pem) (for live `eu-south-2` runs, download and bundle `rds-eu-south-2-bundle.pem` per [ADR-0027](../../docs/adr/0027-eu-smart-grid-and-region-portability.md))
