# AWS Deployment, Verification & Teardown Runbook (`eu-west-1` / `eu-south-2`)

Operator handbook for bootstrapping, deploying, verifying (**🧪**), and tearing down *Building Energy Ops* on AWS `eu-west-1` (Ireland, default) or `eu-south-2` (Spain / Aragon).

- **Architecture & trade-offs:** [ADR-0011](adr/0011-aws-eu-west-1-terraform.md), [ADR-0025](adr/0025-observability.md), [ADR-0026](adr/0026-aws-network-without-nat.md), [ADR-0027](adr/0027-eu-smart-grid-and-region-portability.md), [Threat Model](threat-model.md)
- **IaC design, cost breakdown & US$0 test matrix:** [`infra/terraform/README.md`](../infra/terraform/README.md)

> **Current spend posture: US$0.** Every static, mock-provider, IAM semantics, Trivy security, and ADOT container check runs locally (`make test-terraform`) and in GitHub Actions CI at US$0. Live AWS steps below are marked **🧪** and **incur real AWS charges** (~US$1.26–1.76/month for `persistent` idle plus ~US$0.69 per 4-hour `demo` session). **Always tear down `infra/terraform/demo` immediately after finishing a demo or 🧪 test.**

---

## 1. Cost guardrails & operating rules

1. **EU data residency (`eu-west-1` or `eu-south-2` only).** Both stacks and all child modules restrict `var.aws_region` to `eu-west-1` (Ireland, default) or `eu-south-2` (Spain / Aragon) via Terraform variable validation ([ADR-0027](adr/0027-eu-smart-grid-and-region-portability.md)). The CLI commands below default to `eu-west-1`; substitute `--region eu-south-2` and `aws_region = "eu-south-2"` when targeting Spain.
2. **Never scale to 0 and walk away.** Setting ECS `desired_count = 0` still leaves ALB (~US$24/mo), RDS (~US$16/mo), and Public IPv4 charges accruing. Always run `terraform destroy` in `infra/terraform/demo` after every session.
3. **AWS Budgets alerts only.** The monthly budget in `persistent` notifies at 50 % / 80 % / 100 % actual and 100 % forecasted spend, but **does not terminate resources automatically**.
4. **Zero static IAM keys & zero secrets in Terraform state.** Operators authenticate with AWS IAM Identity Center (SSO); CI uses GitHub OIDC (`environment:terraform-plan`, read-only `plan` only); `demo` creates empty KMS Secrets Manager containers (Option A) populated out-of-band.

---

## 2. Prerequisites (US$0 local gate)

Install the pinned toolchain matching [`.github/workflows/ci.yml`](../.github/workflows/ci.yml):

- **Terraform** `1.17.2` (`>= 1.10.0` for native S3 lockfiles `use_lockfile = true`)
- **TFLint** `v0.66.0` (`tflint-ruleset-aws v0.50.0`)
- **Docker** (ARM64 image builds, Trivy `0.77.0` security scan, ADOT `v0.47.0` config validation)
- **AWS CLI v2** and **Python 3.12+**

Run the complete zero-spend check suite before touching AWS:

```bash
make test-terraform
```

Configure short-lived SSO credentials (never create `AKIA...` IAM user keys):

```bash
aws configure sso --profile energyops-admin
aws sso login --profile energyops-admin
export AWS_PROFILE=energyops-admin
aws sts get-caller-identity
```

---

## 3. One-time `persistent` bootstrap & state migration (🧪)

The `persistent` stack holds shared, low-cost resources protected by `prevent_destroy = true`: KMS CMK, S3 state bucket, 6 immutable ECR repositories (`core-api`, `analytics`, `web`, `keycloak`, `db-init`, `demo-runner`), optional Route 53/ACM/SES (`domain_name = null` by default), AWS Budgets, GitHub OIDC read-only plan role, and account-level X-Ray Transaction Search (`aws/spans`, 100 % indexing).

### 3.1 Bootstrap on local state (enable Budgets first)

```bash
cd infra/terraform/persistent
cp terraform.tfvars.example terraform.tfvars   # gitignored
# Edit terraform.tfvars:
# - Set budget_alert_emails and monthly_budget_usd first.
# - Leave domain_name / auth_domain_name / hosted_zone_id unset unless you own a domain.
# - Set ses_verified_emails for any real sandbox recipient addresses you plan to test.

terraform init
terraform plan
terraform apply
```

Record the outputs:

```bash
STATE_BUCKET="$(terraform output -raw state_bucket_name)"
PLAN_ROLE_ARN="$(terraform output -raw github_actions_plan_role_arn)"
echo "STATE_BUCKET=$STATE_BUCKET"
echo "PLAN_ROLE_ARN=$PLAN_ROLE_ARN"
```

### 3.2 Migrate `persistent` state to S3 (`use_lockfile = true`)

```bash
cp backend.s3.tf.example backend.tf            # key = "persistent/terraform.tfstate", use_lockfile = true
cp backend.hcl.example backend.hcl             # gitignored; set bucket = "<STATE_BUCKET>"

terraform init -migrate-state -backend-config=backend.hcl
terraform plan                                 # expect: No changes
rm -f terraform.tfstate terraform.tfstate.backup
```

### 3.3 Configure GitHub Actions OIDC read-only `plan`

1. In GitHub Repository Settings → **Environments**, create an environment named **`terraform-plan`** and restrict deployment branches to protected/trusted branches (or enable required reviewers). This matches `repo:cgsaxto/building-energy-ops:environment:terraform-plan` in [`persistent/github_oidc.tf`](../infra/terraform/persistent/github_oidc.tf).
2. In Repository Settings → **Variables → Actions**, set:
   - `AWS_TERRAFORM_PLAN_ROLE_ARN` = `<PLAN_ROLE_ARN>`
   - `TF_STATE_BUCKET` = `<STATE_BUCKET>`
   - Optional non-secret overrides if using a custom domain or pinned tag: `TF_PERSISTENT_DOMAIN_NAME`, `TF_PERSISTENT_AUTH_DOMAIN_NAME`, `TF_PERSISTENT_HOSTED_ZONE_ID`, `TF_DEMO_IMAGE_TAG`, `TF_DEMO_NOTIFICATION_FROM_EMAIL`.
3. Trigger [`.github/workflows/terraform-plan.yml`](../.github/workflows/terraform-plan.yml) via `workflow_dispatch` (or a same-repo PR) and review the plan directly in GitHub Actions logs. Confirm:
   - Plan acquires and releases `*.tflock` without writing `*.tfstate`.
   - No `.tfplan` artifact is uploaded and no `apply` step exists.

### 3.4 Pre-flight Step 6 telemetry spike (run once before `demo`)

```bash
# Confirms ADOT Prometheus+SigV4, CloudWatch OTLP metrics & PromQL alarms in eu-west-1,
# and X-Ray Transaction Search (aws/spans).
./infra/terraform/scripts/spike-step6-telemetry.sh
```

If CloudWatch OTLP metrics or PromQL alarms are unavailable on the target account, follow the documented `awsemf` fallback in [`infra/aws/otel/README.md`](../infra/aws/otel/README.md) before proceeding.

---

## 4. Build and push immutable ARM64 images (🧪)

All six Fargate images (`web`, `core-api`, `keycloak`, `analytics`, `db-init`, `demo-runner`) are built for `linux/arm64` and tagged strictly with the 12-character commit SHA (`:latest` is rejected both by ECR immutability and Terraform validation). `web` is rebuilt with the AWS `VITE_OIDC_AUTHORITY`; `core-api`, `keycloak`, and `db-init` bundle the official AWS RDS `eu-west-1` CA certificate ([`rds-eu-west-1-bundle.pem`](../infra/aws/certs/rds-eu-west-1-bundle.pem); when deploying to `eu-south-2`, download and bundle `rds-eu-south-2-bundle.pem` per [ADR-0027](adr/0027-eu-smart-grid-and-region-portability.md)); `demo-runner` packages `tools/simulator` (stdlib-only Python 3.12) for VPC-internal weather imports and demo replay.

```bash
# From repo root (export VITE_OIDC_AUTHORITY=https://auth.<your-domain>/realms/energyops if using a domain):
./infra/terraform/scripts/build-push-images.sh
```

---

## 5. Staged deployment of disposable `demo` stack & VPC weather import (🧪)

You can run the entire Phase 7f Step 1 staged deployment via [`infra/terraform/scripts/deploy-demo-staged.sh`](../infra/terraform/scripts/deploy-demo-staged.sh) (supports `--dry-run` at US$0), or execute the exact steps manually below.

### 5.1 Review plan and apply with all 4 services at `0`

Starting with `desired_count = 0` lets you review and apply the full infrastructure first without ECS deployment circuit-breaker rollbacks before ECR images, Secrets Manager values, and PostgreSQL roles exist.

```bash
cd infra/terraform/demo
cp backend.hcl.example backend.hcl             # gitignored; same STATE_BUCKET
cp terraform.tfvars.example terraform.tfvars   # gitignored; set persistent_state_bucket, image_tag, notification_from_email

terraform init -backend-config=backend.hcl
terraform plan -var='service_desired_counts={web=0,core_api=0,keycloak=0,analytics_worker=0}'
terraform apply -var='service_desired_counts={web=0,core_api=0,keycloak=0,analytics_worker=0}'
```

Then push all 6 immutable ARM64 images (if not pushed in §4):

```bash
../scripts/build-push-images.sh
```

### 5.2 Populate Secrets Manager out-of-band & verify SES sender

```bash
# Generates strong random DB and Keycloak secrets directly in Secrets Manager (zero secrets in state)
# and prints the ses_smtp secret name to populate with real Amazon SES SMTP credentials:
../scripts/populate-demo-secrets.sh
```

- Verify your `notification_from_email` identity (or domain + DKIM) in Amazon SES (`eu-west-1`).
- Demo staff accounts use SES mailbox simulator addresses (`success+<user>@simulator.amazonses.com`) via `db/demo-aws/` and [`infra/aws/keycloak/realm-energyops.json`](../infra/aws/keycloak/realm-energyops.json) so SES sandbox accepts deliveries without rejecting `.example`.

### 5.3 Verify Step 3 IAM boundaries against real S3 (optional temporary SSO assumption)

```bash
# Temporarily allow your SSO role ARN to assume core-api / analytics-worker task roles:
CALLER_ROLE_ARN="$(aws sts get-caller-identity --query Arn --output text | sed -E 's|:sts::([0-9]+):assumed-role/([^/]+)/.*|:iam::\1:role/\2|')"
terraform apply \
  -var='service_desired_counts={web=0,core_api=0,keycloak=0,analytics_worker=0}' \
  -var="allow_task_role_assumption_principal_arns=[\"${CALLER_ROLE_ARN}\"]"

../scripts/verify-step3-iam.sh

# Immediately revoke operator assumption:
terraform apply \
  -var='service_desired_counts={web=0,core_api=0,keycloak=0,analytics_worker=0}' \
  -var='allow_task_role_assumption_principal_arns=[]'
```

### 5.4 Run the one-off `db-init` task (PostgreSQL 17 roles & Keycloak DB)

```bash
CLUSTER="$(terraform output -raw ecs_cluster_name)"
DB_INIT_TD="$(terraform output -json ecs_task_definition_arns | python3 -c 'import json,sys; print(json.load(sys.stdin)["db-init"])')"
SUBNETS="$(terraform output -json public_subnet_ids | python3 -c 'import json,sys; print(",".join(json.load(sys.stdin)))')"
DB_INIT_SG="$(terraform output -json security_group_ids | python3 -c 'import json,sys; print(json.load(sys.stdin)["db-init"])')"

TASK_ARN="$(aws ecs run-task --region eu-west-1 --cluster "$CLUSTER" --launch-type FARGATE \
  --task-definition "$DB_INIT_TD" \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$DB_INIT_SG],assignPublicIp=ENABLED}" \
  --query 'tasks[0].taskArn' --output text)"
aws ecs wait tasks-stopped --region eu-west-1 --cluster "$CLUSTER" --tasks "$TASK_ARN"
aws ecs describe-tasks --region eu-west-1 --cluster "$CLUSTER" --tasks "$TASK_ARN" \
  --query 'tasks[0].containers[0].exitCode' --output text   # expect: 0
```

### 5.5 Start services strictly in order: Keycloak → core-api → web (worker via autoscaling)

```bash
# 1. Start Keycloak first (ECS Exec temporarily enabled for kcadm.sh bootstrap):
terraform apply \
  -var='service_desired_counts={web=0,core_api=0,keycloak=1,analytics_worker=0}' \
  -var='enable_execute_command=true'
aws ecs wait services-stable --region eu-west-1 --cluster "$CLUSTER" \
  --services "$(terraform output -json ecs_service_names | python3 -c 'import json,sys; print(json.load(sys.stdin)["keycloak"])')"

# Set a strong non-dev password (>=12 chars, never "demo") on all 5 Brightwater Keycloak users:
../scripts/keycloak-admin.sh set-demo-passwords

# 2. Start core-api second (Flyway runs db/migration,db/demo,db/demo-aws and fetches Keycloak JWKS):
terraform apply \
  -var='service_desired_counts={web=0,core_api=1,keycloak=1,analytics_worker=0}' \
  -var='enable_execute_command=true'
aws ecs wait services-stable --region eu-west-1 --cluster "$CLUSTER" \
  --services "$(terraform output -json ecs_service_names | python3 -c 'import json,sys; print(json.load(sys.stdin)["core-api"])')"

# 3. Start web third (analytics-worker stays at 0 and scales automatically via Step 5 autoscaling):
terraform apply \
  -var='service_desired_counts={web=1,core_api=1,keycloak=1,analytics_worker=0}' \
  -var='enable_execute_command=true'
aws ecs wait services-stable --region eu-west-1 --cluster "$CLUSTER" \
  --services "$(terraform output -json ecs_service_names | python3 -c 'import json,sys; print(json.load(sys.stdin)["web"])')"

# Run live Step 4 verification (incl. cross-task port-8081 probe while ECS Exec is on):
../scripts/verify-step4-services.sh
```

> Keep `enable_execute_command = true` only through §5.6–§5.7 (`keycloak-admin.sh` & Step 4 acceptance), then disable it immediately with `terraform apply -var='enable_execute_command=false'`.

### 5.6 Import Met Éireann weather & run Brightwater story in VPC (Phase 7f Steps 2–3)

Met Éireann imports can take several minutes and exceed ALB and nginx's 60-second default timeouts. Run the one-off `demo-runner` Fargate task inside the same VPC so it calls `http://core-api.energyops.internal:8080` directly (600-second timeout) while fetching tokens from `https://auth.<domain>` using Secrets Manager's `DEMO_RUNNER_CLIENT_SECRET`.

> **Fresh database rule:** Every `brightwater-oct-2026` story run requires a completely fresh database (the recommended path is a fresh `terraform destroy` + staged `apply` of `infra/terraform/demo`). `simulator run-story` fails fast before importing weather if `GET /api/v1/cases?limit=1` returns any existing case.

```bash
# 1. Temporarily enable the confidential `demo-runner` client in Keycloak:
../scripts/keycloak-admin.sh enable-demo-runner

# 2. Run weather import + Brightwater story replay + Cork annual savings check in one VPC task
#    (prompts silently for DEMO_PASSWORD if unset; streams /energyops/demo/demo-runner logs):
../scripts/run-demo-task.sh run-story --story brightwater-oct-2026

#    (Or run weather import alone before an interactive replay:)
#    ../scripts/run-demo-task.sh import-weather --timeout 600

# 3. Immediately disable `demo-runner` once the story finishes:
../scripts/keycloak-admin.sh disable-demo-runner
```

### 5.7 Full 8-item acceptance verification (Phase 7f Step 4)

Run the master acceptance suite [`infra/terraform/scripts/verify-step7f-acceptance.sh`](../infra/terraform/scripts/verify-step7f-acceptance.sh) (supports `--dry-run` at US$0), which orchestrates VPC-internal API checks, disposable-account revocation, external security/CSP checks, and linked infrastructure checks, and installs an `EXIT` safety trap that always deletes `revoke.test` and disables `demo-runner`:

```bash
# Run all automated checks (#1–#4a, #7, #8a) plus linked infra checks (#4b, #5, #6):
../scripts/verify-step7f-acceptance.sh --with-infra-checks

# Re-test Step 5 scaling after leaving the queue idle for >6 hours (PR #6 keep-alive):
../scripts/verify-step5-scaling.sh --check-6h-idle --observe-cycle

# Immediately disable ECS Exec once bootstrap and acceptance finish:
terraform apply -var='enable_execute_command=false'
```

| # | Acceptance area | Pass criterion | Automated / manual check |
|---|---|---|---|
| 1 | **Demo story** | All outcomes match; Cork `EN-2026-0001` is `RECOVERED` + `INDICATIVE`, `annualKwh` ≈ `19,303 kWh` (`CLOSED`) | `simulator verify-acceptance --checks story` |
| 2 | **RBAC** | `fm.cork` sees only Cork (`CRK-01`; out-of-scope returns 403/404); `viewer` sees daily data only (`granularity=hour` → `403`, `granularity=day` → `200`) | `simulator verify-acceptance --checks rbac` |
| 3 | **Revocation** | Disposable `revoke.test` (`FACILITY_MANAGER` + `STAFF`) loses last platform role (keeps `STAFF` per ADR-0022) → fresh token returns `403` on API & staff directory clears role → `revoke.test` deleted | `keycloak-admin.sh` + `--checks revocation-before,revocation-after` |
| 4 | **Reports** | Downloaded PDF SHA-256 matches metadata, `ETag`, and `Repr-Digest`; task role cannot delete `reports/*` | `--checks report` + [`verify-step3-iam.sh`](../infra/terraform/scripts/verify-step3-iam.sh) |
| 5 | **Worker** | Completes `0 → 1 → 0` scaling; zero alarms on empty queue | [`verify-step5-scaling.sh`](../infra/terraform/scripts/verify-step5-scaling.sh) `--observe-cycle` |
| 6 | **Telemetry** | Full 8-span trace in X-Ray (`aws/spans`); shared `traceId` correlates logs across `core-api` and `analytics-worker` | [`verify-step6-telemetry.sh`](../infra/terraform/scripts/verify-step6-telemetry.sh) `--fault-test-collector` |
| 7 | **External security** | Public `/actuator/*` and Keycloak `/admin` + `/realms/master` blocked externally; `demo` password, `energyops-console` password grant, old `meter-ingestion-dev-secret`, and disabled `demo-runner` rejected (`400`/`401`) | `--checks external,demo-runner-disabled` |
| 8 | **Browser & CSP** | Strict `Content-Security-Policy` headers (no `localhost`, exact `auth` origin, `frame-ancestors 'none'`) + zero DevTools Console errors or CSP violations during PKCE sign-in, charts, and PDF download | `--checks external` + manual DevTools walkthrough |

---

## 6. Teardown & zero-leakage billing audit (mandatory)

Run immediately when the live demo or 🧪 verification session ends.

### 6.1 Destroy `demo`

```bash
cd infra/terraform/demo
terraform destroy
```

### 6.2 Verify zero leftover `demo` resources (anti-leak checklist)

```bash
# 1. Disposable Resource Group must return zero resources:
aws resource-groups list-group-resources --group-name energyops-demo --region eu-west-1

# 2. Direct billable-service spot checks (all should show zero energyops-demo resources):
aws elbv2 describe-load-balancers --region eu-west-1 --query 'LoadBalancers[?starts_with(LoadBalancerName, `energyops-demo`)].LoadBalancerName'
aws rds describe-db-instances --region eu-west-1 --query 'DBInstances[?starts_with(DBInstanceIdentifier, `energyops-demo`)].DBInstanceIdentifier'
aws ecs list-clusters --region eu-west-1
aws ec2 describe-nat-gateways --region eu-west-1 --filter Name=state,Values=available,pending --query 'NatGateways[].NatGatewayId'
aws ec2 describe-addresses --region eu-west-1 --query 'Addresses[].PublicIp'
aws sqs list-queues --region eu-west-1 --queue-name-prefix analysis-
aws secretsmanager list-secrets --region eu-west-1 --query 'SecretList[?starts_with(Name, `energyops-demo/`)].Name'
aws logs describe-log-groups --region eu-west-1 --log-group-name-prefix /energyops/demo --query 'logGroups[].logGroupName'
```

### 6.3 Confirm `persistent` is completely untouched

```bash
cd ../persistent
terraform plan                                 # expect: No changes
```

### 6.4 Permanent full-account decommission (optional — only when retiring `persistent` too)

Only if you want to remove the ~US$1.26–1.76/month persistent baseline completely:

1. Temporarily remove `prevent_destroy = true` in `persistent/state_bucket.tf`, `kms.tf`, `ecr.tf`, and `dns_acm.tf` (do not commit).
2. Migrate `persistent` state back to local (`rm backend.tf && terraform init -migrate-state`), empty all versions/delete markers in the state S3 bucket and all ECR images, then run `terraform destroy`.
3. Note that KMS keys enter a minimum 7-day pending deletion window (`deletion_window_in_days`) during which AWS does not charge the US$1/month CMK fee.

---

## 7. Live AWS verification run log (acceptance gate)

Complete all rows below on a real AWS account, destroy `demo`, commit the filled evidence table, and then mark Phase 7e complete in [`docs/roadmap.md`](roadmap.md).

| # | 🧪 Item | Script / Command | Pass criterion | Status | Date · Commit SHA · Evidence |
|---|---|---|---|---|---|
| 1 | `persistent` bootstrap, S3 state migration & Budgets | §3.1–§3.2 (`terraform init -migrate-state`) | `terraform plan` shows `No changes`; `.tflock` locking works; budget emails confirmed | Pending *(US$0 — no AWS account yet)* | — |
| 2 | GitHub Actions OIDC read-only `plan` review | [`.github/workflows/terraform-plan.yml`](../.github/workflows/terraform-plan.yml) | Plan succeeds via `environment:terraform-plan`; `*.tfstate` write denied; no `.tfplan` uploaded; plan reviewed | Pending | — |
| 3 | Step 6 pre-flight OTLP & Transaction Search spike | [`spike-step6-telemetry.sh`](../infra/terraform/scripts/spike-step6-telemetry.sh) | ADOT Prometheus+SigV4 works; CloudWatch OTLP metrics & PromQL alarms work in `eu-west-1` (or `awsemf` fallback applied); X-Ray `aws/spans` captures 8 spans | Pending | — |
| 4 | Step 3 task-role S3 & KMS enforcement | [`verify-step3-iam.sh`](../infra/terraform/scripts/verify-step3-iam.sh) | `core-api` Put/Get `reports/*` = 200, Delete `reports/*` = 403 `AccessDenied`; `analytics-worker` missing `jobs/*` Get = 404 `NoSuchKey` | Pending | — |
| 5 | Step 4 ECS services, ALB path rules, `db-init`, SES & console | [`verify-step4-services.sh`](../infra/terraform/scripts/verify-step4-services.sh) | Console login & query work; `/admin` & `/realms/master` = 404; public `/actuator/*` blocked; single `core-api` rebuild recovers `/api` without restarting `web`; cross-task `core-api:8081` unreachable | Pending | — |
| 6 | Step 5 worker `0 → 1 → 0` scaling & 6-hour idle re-test | [`verify-step5-scaling.sh`](../infra/terraform/scripts/verify-step5-scaling.sh) | Zero alarms when empty & worker = 0; `0 → 1 → 0` completes without interrupting in-flight job; passes again after >6 h idle (`--check-6h-idle --observe-cycle`) | Pending | — |
| 7 | Step 6 telemetry fault isolation & `traceId` log correlation | [`verify-step6-telemetry.sh`](../infra/terraform/scripts/verify-step6-telemetry.sh) `--fault-test-collector` | Stopping `otel-collector` keeps `core-api` healthy; 8-span trace visible in X-Ray; single `traceId` Logs Insights query returns logs from both services | Pending | — |
| 8 | Live runtime nuances (S3 path-style & nginx Cloud Map DNS) | Observed during #5–#7 | `worker.py` `addressing_style="path"` works against `eu-west-1` S3; nginx resolves `core-api.energyops.internal` via `169.254.169.253` (or `vpc_dns_resolver_ip`) | Pending | — |
| 9 | Phase 7f Steps 1–3 staged deploy, VPC weather import & Brightwater story | [`deploy-demo-staged.sh`](../infra/terraform/scripts/deploy-demo-staged.sh) + [`run-demo-task.sh`](../infra/terraform/scripts/run-demo-task.sh) `run-story` + [`keycloak-admin.sh`](../infra/terraform/scripts/keycloak-admin.sh) `disable-demo-runner` | Staged boot `0 → Keycloak → core-api → web` succeeds; fresh-DB weather import & `brightwater-oct-2026` match story (Cork `RECOVERED` + `INDICATIVE`, `annualKwh` ≈ `19,303 kWh`); `demo-runner` disabled afterwards | Pending | — |
| 10 | Phase 7f Step 4 automated acceptance (story, RBAC, revocation, report SHA-256, external security & CSP headers) | [`verify-step7f-acceptance.sh`](../infra/terraform/scripts/verify-step7f-acceptance.sh) | `fm.cork` Cork-only, `viewer` daily-only (`403` hourly); disposable `revoke.test` loses role (`403` + cleared from staff directory) and is deleted; PDF SHA-256 matches metadata/`ETag`/`Repr-Digest`; external `/actuator/*`, `/admin`, `/realms/master`, `demo` password, old dev secret, and disabled `demo-runner` all rejected; strict CSP headers pass | Pending | — |
| 11 | Phase 7f Step 4 browser DevTools sign-off | Manual Chrome/Firefox DevTools on `https://<console>` | Interactive PKCE login, portfolio/building charts, case `EN-2026-0001`, and PDF download complete with **0 Console errors** and **0 CSP violations** | Pending | — |
| 12 | Post-test `demo` teardown & zero-leak audit | §6.1–§6.3 (`terraform destroy` + AWS CLI checks) | `energyops-demo` Resource Group empty; 0 ALB/RDS/ECS/NAT/EIP left; `persistent` `terraform plan` = `No changes` | Pending | — |

---

## 8. Troubleshooting & documented fallbacks

- **Nginx cannot resolve `core-api.energyops.internal` via `169.254.169.253`:** Switch `nginx_resolver_ip` in `demo/terraform.tfvars` to `terraform output -raw vpc_dns_resolver_ip` (default `10.42.0.2`, already permitted in `modules/network/security_groups.tf`).
- **CloudWatch OTLP metrics / PromQL alarms unsupported on target account:** Follow the `awsemf` fallback in [`infra/aws/otel/README.md`](../infra/aws/otel/README.md) and set `enable_promql_app_alarms = false`.
- **SES rejects recipient email in sandbox mode:** Verify the sender identity and use `success+<user>@simulator.amazonses.com` (already seeded by `db/demo-aws/` and `infra/aws/keycloak/realm-energyops.json`) or add verified recipient addresses to `ses_verified_emails` in `persistent`.
- **`terraform plan` lock contention in CI:** `.github/workflows/terraform-plan.yml` sets `cancel-in-progress: false` and `-lock-timeout=5m`. If a manual local run crashes leaving a stale `.tflock` object, inspect it in S3 before running `terraform force-unlock <LOCK_ID>`.
