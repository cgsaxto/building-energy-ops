#!/usr/bin/env python3
"""Offline AWS IAM + S3/SQS/OIDC policy semantics evaluator for infra/terraform.

Extracts the ACTUAL rendered IAM, S3 bucket, and SQS queue policies directly from:
  - `terraform -chdir=infra/terraform/demo test -filter=tests/data.tftest.hcl -verbose -json`
  - `terraform -chdir=infra/terraform/persistent test -filter=tests/persistent.tftest.hcl -verbose -json`

Evaluates AWS IAM decision logic (Explicit Deny > Explicit Allow > Implicit Deny), including
`NotResource`, condition operators, resource-policy intersection (`aws:SecureTransport`), S3's
404 NoSuchKey vs 403 AccessDenied rule (bucket-level `s3:ListBucket` without `s3:prefix`), and
GitHub Actions OIDC plan-role data-plane boundaries (even when combined with `ReadOnlyAccess`).
"""

from __future__ import annotations

import argparse
import copy
import fnmatch
import json
import subprocess
import sys
from pathlib import Path
from typing import Any

BUCKET_ARN = "arn:aws:s3:::energyops-demo-data-123456789012-eu-west-1"
TFSTATE_BUCKET_ARN = "arn:aws:s3:::energyops-tfstate-123456789012-eu-west-1"
KMS_KEY_ARN = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
OTHER_KMS_ARN = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-ffffffffffff"
REQ_QUEUE_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests"
REQ_DLQ_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests-dlq"
RES_QUEUE_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-results"
RES_DLQ_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-results-dlq"
RDS_MASTER_SECRET_ARN = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
RDS_INSTANCE_ARN = "arn:aws:rds:eu-west-1:123456789012:db:energyops-demo-postgres"
SECRET_ARNS = {
    "db_owner": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-owner-AAAAAA",
    "db_app": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-app-BBBBBB",
    "db_keycloak": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/keycloak-CCCCCC",
    "keycloak_admin": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/bootstrap-admin-DDDDDD",
    "keycloak_clients": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/client-secrets-EEEEEE",
    "ses_smtp": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/ses/smtp-credentials-FFFFFF",
}

# Faithful subset of AWS managed policy arn:aws:iam::aws:policy/ReadOnlyAccess relevant to plan
# refresh and data-plane boundary testing (notably includes s3:Get* / s3:List* on * and excludes
# secretsmanager:GetSecretValue and kms:Decrypt).
AWS_READONLY_MANAGED_MODEL: dict[str, Any] = {
    "Version": "2012-10-17",
    "Statement": [
        {
            "Sid": "SimulatedAwsReadOnlyAccess",
            "Effect": "Allow",
            "Action": [
                "s3:Get*",
                "s3:List*",
                "ec2:Describe*",
                "ecs:Describe*",
                "ecs:List*",
                "rds:Describe*",
                "rds:DownloadDBLogFilePortion",
                "kms:Describe*",
                "kms:Get*",
                "kms:List*",
                "secretsmanager:DescribeSecret",
                "secretsmanager:GetResourcePolicy",
                "secretsmanager:ListSecrets",
            ],
            "Resource": "*",
        }
    ],
}


def as_list(value: Any) -> list[Any]:
    return value if isinstance(value, list) else [value]


def match_action(pattern: str, action: str) -> bool:
    return fnmatch.fnmatchcase(action.lower(), pattern.lower())


def match_resource(pattern: str, resource: str) -> bool:
    return fnmatch.fnmatchcase(resource, pattern)


def match_condition(condition: dict[str, Any] | None, context: dict[str, str]) -> bool:
    if not condition:
        return True
    for operator, checks in condition.items():
        for key, expected_raw in checks.items():
            expected_values = [str(v) for v in as_list(expected_raw)]
            actual = context.get(key)
            if actual is None:
                return False
            if operator == "Bool":
                if not any(actual.lower() == exp.lower() for exp in expected_values):
                    return False
            elif operator == "StringEquals":
                if not any(actual == exp for exp in expected_values):
                    return False
            elif operator == "StringLike":
                if not any(fnmatch.fnmatchcase(actual, exp) for exp in expected_values):
                    return False
            else:
                raise AssertionError(f"Unsupported IAM condition operator in evaluator: {operator}")
    return True


def evaluate_policy_set(
    policies: list[dict[str, Any]],
    action: str,
    resource: str,
    context: dict[str, str] | None = None,
) -> str:
    """Returns 'EXPLICIT_DENY', 'ALLOW', or 'IMPLICIT_DENY' per AWS IAM evaluation rules."""
    ctx = {"aws:SecureTransport": "true"}
    if context:
        ctx.update(context)

    allowed = False
    for policy in policies:
        for stmt in as_list(policy.get("Statement", [])):
            actions = as_list(stmt.get("Action", []))
            if not any(match_action(p, action) for p in actions):
                continue
            if "Resource" in stmt:
                resources = as_list(stmt["Resource"])
                if not any(match_resource(r, resource) for r in resources):
                    continue
            elif "NotResource" in stmt:
                not_resources = as_list(stmt["NotResource"])
                if any(match_resource(r, resource) for r in not_resources):
                    continue
            else:
                continue
            if not match_condition(stmt.get("Condition"), ctx):
                continue
            if stmt["Effect"] == "Deny":
                return "EXPLICIT_DENY"
            if stmt["Effect"] == "Allow":
                allowed = True
    return "ALLOW" if allowed else "IMPLICIT_DENY"


def evaluate_with_resource_policy(
    identity_policies: list[dict[str, Any]],
    resource_policy: dict[str, Any],
    action: str,
    resource: str,
    context: dict[str, str] | None = None,
) -> str:
    """Evaluates identity policies combined with an S3/SQS resource policy."""
    res_decision = evaluate_policy_set([resource_policy], action, resource, context)
    if res_decision == "EXPLICIT_DENY":
        return "EXPLICIT_DENY"
    return evaluate_policy_set(identity_policies, action, resource, context)


def simulate_s3_get_missing_object(
    identity_policies: list[dict[str, Any]],
    bucket_policy: dict[str, Any],
    bucket_arn: str,
    key: str,
    secure_transport: bool = True,
) -> str:
    """Models AWS S3's exact 404 NoSuchKey vs 403 AccessDenied rule for a missing key.

    1. Evaluate s3:GetObject on <bucket>/<key>. If denied -> 403 AccessDenied.
    2. Because the object does not exist, S3 checks s3:ListBucket on <bucket> WITHOUT
       populating s3:prefix in the request context. If allowed -> 404 NoSuchKey; else 403.
    """
    ctx = {"aws:SecureTransport": "true" if secure_transport else "false"}
    obj_decision = evaluate_with_resource_policy(
        identity_policies, bucket_policy, "s3:GetObject", f"{bucket_arn}/{key}", ctx
    )
    if obj_decision != "ALLOW":
        return "403 AccessDenied"

    # Crucial AWS S3 behavior: missing-key disambiguation evaluates s3:ListBucket with NO s3:prefix.
    list_decision = evaluate_with_resource_policy(
        identity_policies, bucket_policy, "s3:ListBucket", bucket_arn, ctx
    )
    return "404 NoSuchKey" if list_decision == "ALLOW" else "403 AccessDenied"


def load_rendered_policies(demo_dir: Path, json_file: Path | None) -> dict[str, Any]:
    if json_file is not None:
        lines = json_file.read_text(encoding="utf-8").splitlines()
    else:
        proc = subprocess.run(
            [
                "terraform",
                f"-chdir={demo_dir}",
                "test",
                "-filter=tests/data.tftest.hcl",
                "-verbose",
                "-json",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            sys.stderr.write(proc.stdout)
            sys.stderr.write(proc.stderr)
            raise RuntimeError(f"terraform test failed with exit code {proc.returncode}")
        lines = proc.stdout.splitlines()

    test_state = None
    for line in lines:
        if not line.strip():
            continue
        event = json.loads(line)
        if (
            event.get("type") == "test_state"
            and event.get("@testrun") == "data_module_enforces_s3_sqs_rds_secrets_iam_and_destroys_cleanly"
        ):
            test_state = event["test_state"]
            break

    if test_state is None:
        raise RuntimeError("Could not find test_state event for data.tftest.hcl apply run")

    policies: dict[str, Any] = {
        "core_api": [],
        "worker": [],
        "execution_secrets": {},
        "sqs_queue_policies": {},
        "s3_bucket_policy": None,
    }
    for res in test_state["root_module"]["resources"]:
        addr = res["address"]
        vals = res["values"]
        if addr in (
            "aws_iam_role_policy.core_api_s3",
            "aws_iam_role_policy.core_api_kms",
            "aws_iam_role_policy.core_api_sqs",
            "aws_iam_role_policy.core_api_telemetry",
        ):
            policies["core_api"].append(json.loads(vals["policy"]))
        elif addr in (
            "aws_iam_role_policy.analytics_worker_s3",
            "aws_iam_role_policy.analytics_worker_kms",
            "aws_iam_role_policy.analytics_worker_sqs",
            "aws_iam_role_policy.analytics_worker_telemetry",
        ):
            policies["worker"].append(json.loads(vals["policy"]))
        elif res["type"] == "aws_iam_role_policy" and res["name"] == "execution_secrets":
            policies["execution_secrets"][res["index"]] = json.loads(vals["policy"])
        elif addr == "aws_s3_bucket_policy.app":
            policies["s3_bucket_policy"] = json.loads(vals["policy"])
        elif res["type"] == "aws_sqs_queue_policy" and res["name"] == "deny_insecure_transport":
            policies["sqs_queue_policies"][res["index"]] = json.loads(vals["policy"])

    assert len(policies["core_api"]) == 4, f"Expected 4 core-api policies, got {len(policies['core_api'])}"
    assert len(policies["worker"]) == 4, f"Expected 4 worker policies, got {len(policies['worker'])}"
    assert policies["s3_bucket_policy"] is not None, "Missing S3 bucket policy in test_state"
    assert len(policies["sqs_queue_policies"]) == 4, f"Expected 4 SQS queue policies, got {len(policies['sqs_queue_policies'])}"
    return policies


def load_persistent_oidc_policies(persistent_dir: Path) -> dict[str, Any]:
    proc = subprocess.run(
        [
            "terraform",
            f"-chdir={persistent_dir}",
            "test",
            "-filter=tests/persistent.tftest.hcl",
            "-verbose",
            "-json",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        sys.stderr.write(proc.stdout)
        sys.stderr.write(proc.stderr)
        raise RuntimeError(f"persistent terraform test failed with exit code {proc.returncode}")

    test_plan = None
    for line in proc.stdout.splitlines():
        if not line.strip():
            continue
        event = json.loads(line)
        if (
            event.get("type") == "test_plan"
            and event.get("@testrun") == "defaults_skip_public_dns_acm_ses_domain_and_budget"
        ):
            test_plan = event["test_plan"]
            break

    if test_plan is None:
        raise RuntimeError("Could not find test_plan event for persistent.tftest.hcl")

    result: dict[str, Any] = {
        "github_plan_assume": None,
        "github_plan_state": None,
        "github_plan_readonly_arn": None,
        "tfstate_bucket_policy": None,
    }
    for rc in test_plan["resource_changes"]:
        addr = rc["address"]
        after = rc["change"]["after"] or {}
        if addr == "aws_iam_role.github_plan":
            result["github_plan_assume"] = json.loads(after["assume_role_policy"])
        elif addr == "aws_iam_role_policy.github_plan_state":
            result["github_plan_state"] = json.loads(after["policy"])
        elif addr == "aws_iam_role_policy_attachment.github_plan_readonly":
            result["github_plan_readonly_arn"] = after["policy_arn"]
        elif addr == "aws_s3_bucket_policy.tfstate":
            result["tfstate_bucket_policy"] = json.loads(after["policy"])

    assert result["github_plan_assume"] is not None, "Missing github_plan assume_role_policy"
    assert result["github_plan_state"] is not None, "Missing github_plan_state policy"
    assert result["github_plan_readonly_arn"] == "arn:aws:iam::aws:policy/ReadOnlyAccess", (
        f"Unexpected managed policy on github_plan: {result['github_plan_readonly_arn']}"
    )
    assert result["tfstate_bucket_policy"] is not None, "Missing tfstate bucket policy"
    return result


def expect(actual: str, expected: str, label: str) -> None:
    if actual != expected:
        raise AssertionError(f"{label}: expected {expected}, got {actual}")


def run_assertions(policies: dict[str, Any]) -> int:
    core = policies["core_api"]
    worker = policies["worker"]
    bucket_pol = policies["s3_bucket_policy"]
    sqs_pols = policies["sqs_queue_policies"]
    exec_pols = policies["execution_secrets"]
    checks = 0

    def check(actual: str, expected: str, label: str) -> None:
        nonlocal checks
        expect(actual, expected, label)
        checks += 1

    # --- 1. core-api S3 report/drop/archive/jobs matrix (Step 3 completion criteria) ---
    report_obj = f"{BUCKET_ARN}/reports/EN-2026-0001/ver-1/sha256.pdf"
    drop_obj = f"{BUCKET_ARN}/meter-drop/2026-10-05.csv"
    archive_obj = f"{BUCKET_ARN}/raw-archive/2026-10-05.csv"
    job_obj = f"{BUCKET_ARN}/jobs/0192a000/results.json"

    check(evaluate_with_resource_policy(core, bucket_pol, "s3:PutObject", report_obj), "ALLOW", "core-api PutObject reports/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:GetObject", report_obj), "ALLOW", "core-api GetObject reports/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteObject", report_obj), "EXPLICIT_DENY", "core-api DeleteObject reports/* denied")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteObjectVersion", report_obj), "EXPLICIT_DENY", "core-api DeleteObjectVersion reports/* denied")

    check(evaluate_with_resource_policy(core, bucket_pol, "s3:GetObject", drop_obj), "ALLOW", "core-api GetObject meter-drop/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:PutObject", drop_obj), "ALLOW", "core-api PutObject meter-drop/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteObject", drop_obj), "ALLOW", "core-api DeleteObject meter-drop/*")

    check(evaluate_with_resource_policy(core, bucket_pol, "s3:GetObject", archive_obj), "ALLOW", "core-api GetObject raw-archive/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:PutObject", archive_obj), "ALLOW", "core-api PutObject raw-archive/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteObject", archive_obj), "EXPLICIT_DENY", "core-api DeleteObject raw-archive/* denied")

    check(evaluate_with_resource_policy(core, bucket_pol, "s3:GetObject", job_obj), "ALLOW", "core-api GetObject jobs/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:PutObject", job_obj), "ALLOW", "core-api PutObject jobs/*")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteObject", job_obj), "EXPLICIT_DENY", "core-api DeleteObject jobs/* denied")

    check(evaluate_with_resource_policy(core, bucket_pol, "s3:ListBucket", BUCKET_ARN), "ALLOW", "core-api ListBucket")
    check(evaluate_with_resource_policy(core, bucket_pol, "s3:DeleteBucket", BUCKET_ARN), "IMPLICIT_DENY", "core-api DeleteBucket denied")
    check(simulate_s3_get_missing_object(core, bucket_pol, BUCKET_ARN, "jobs/0192a000/results.json"), "404 NoSuchKey", "core-api missing job result returns 404")
    check(
        evaluate_with_resource_policy(core, bucket_pol, "s3:GetObject", report_obj, {"aws:SecureTransport": "false"}),
        "EXPLICIT_DENY",
        "core-api non-TLS S3 GetObject blocked by bucket policy",
    )

    # --- 2. analytics-worker S3 matrix + 404 NoSuchKey rule ---
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:GetObject", job_obj), "ALLOW", "worker GetObject jobs/*")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:PutObject", job_obj), "ALLOW", "worker PutObject jobs/*")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:DeleteObject", job_obj), "IMPLICIT_DENY", "worker DeleteObject jobs/* denied")
    check(
        simulate_s3_get_missing_object(worker, bucket_pol, BUCKET_ARN, "jobs/0192a000/results.json"),
        "404 NoSuchKey",
        "worker missing job result returns 404 NoSuchKey (not 403)",
    )
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:GetObject", report_obj), "IMPLICIT_DENY", "worker GetObject reports/* denied")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:PutObject", report_obj), "IMPLICIT_DENY", "worker PutObject reports/* denied")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:DeleteObject", report_obj), "IMPLICIT_DENY", "worker DeleteObject reports/* denied")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:GetObject", drop_obj), "IMPLICIT_DENY", "worker GetObject meter-drop/* denied")
    check(evaluate_with_resource_policy(worker, bucket_pol, "s3:GetObject", archive_obj), "IMPLICIT_DENY", "worker GetObject raw-archive/* denied")
    check(
        evaluate_with_resource_policy(worker, bucket_pol, "s3:GetObject", job_obj, {"aws:SecureTransport": "false"}),
        "EXPLICIT_DENY",
        "worker non-TLS S3 GetObject blocked by bucket policy",
    )

    # --- 3. Mutation self-tests proving the evaluator catches broken 404/ListBucket policies ---
    mutated_prefix = copy.deepcopy(worker)
    mutated_count = 0
    for pol in mutated_prefix:
        for stmt in as_list(pol.get("Statement", [])):
            if "s3:ListBucket" in as_list(stmt.get("Action", [])):
                stmt["Condition"] = {"StringLike": {"s3:prefix": ["jobs/*"]}}
                mutated_count += 1
    assert mutated_count == 1, f"Expected exactly 1 worker ListBucket statement to mutate, found {mutated_count}"
    check(
        simulate_s3_get_missing_object(mutated_prefix, bucket_pol, BUCKET_ARN, "jobs/0192a000/results.json"),
        "403 AccessDenied",
        "mutation self-test: adding s3:prefix condition breaks 404 -> 403",
    )

    mutated_no_list = copy.deepcopy(worker)
    for pol in mutated_no_list:
        pol["Statement"] = [
            s for s in as_list(pol.get("Statement", [])) if "s3:ListBucket" not in as_list(s.get("Action", []))
        ]
    check(
        simulate_s3_get_missing_object(mutated_no_list, bucket_pol, BUCKET_ARN, "jobs/0192a000/results.json"),
        "403 AccessDenied",
        "mutation self-test: removing s3:ListBucket breaks 404 -> 403",
    )

    # --- 4. KMS least-privilege matrix ---
    for role_name, role_policies in (("core-api", core), ("analytics-worker", worker)):
        check(evaluate_policy_set(role_policies, "kms:GenerateDataKey", KMS_KEY_ARN), "ALLOW", f"{role_name} kms:GenerateDataKey")
        check(evaluate_policy_set(role_policies, "kms:Decrypt", KMS_KEY_ARN), "ALLOW", f"{role_name} kms:Decrypt")
        check(evaluate_policy_set(role_policies, "kms:Decrypt", OTHER_KMS_ARN), "IMPLICIT_DENY", f"{role_name} kms:Decrypt foreign key denied")
        check(evaluate_policy_set(role_policies, "kms:ScheduleKeyDeletion", KMS_KEY_ARN), "IMPLICIT_DENY", f"{role_name} kms:ScheduleKeyDeletion denied")

    # --- 5. SQS matrix + TLS enforcement ---
    for q_key, q_arn in (
        ("analysis_requests", REQ_QUEUE_ARN),
        ("analysis_requests_dlq", REQ_DLQ_ARN),
        ("analysis_results", RES_QUEUE_ARN),
        ("analysis_results_dlq", RES_DLQ_ARN),
    ):
        check(evaluate_with_resource_policy(core, sqs_pols[q_key], "sqs:GetQueueUrl", q_arn), "ALLOW", f"core-api GetQueueUrl {q_key}")

    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests"], "sqs:SendMessage", REQ_QUEUE_ARN), "ALLOW", "core-api SendMessage analysis-requests")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests"], "sqs:GetQueueAttributes", REQ_QUEUE_ARN), "ALLOW", "core-api GetQueueAttributes analysis-requests (PR #6)")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests"], "sqs:ReceiveMessage", REQ_QUEUE_ARN), "IMPLICIT_DENY", "core-api ReceiveMessage analysis-requests denied")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests"], "sqs:SendMessage", REQ_QUEUE_ARN, {"aws:SecureTransport": "false"}), "EXPLICIT_DENY", "core-api non-TLS SQS blocked")

    for act in ("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes"):
        check(evaluate_with_resource_policy(core, sqs_pols["analysis_results"], act, RES_QUEUE_ARN), "ALLOW", f"core-api {act} analysis-results")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_results"], "sqs:SendMessage", RES_QUEUE_ARN), "IMPLICIT_DENY", "core-api SendMessage analysis-results denied")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests_dlq"], "sqs:GetQueueAttributes", REQ_DLQ_ARN), "ALLOW", "core-api GetQueueAttributes requests-dlq")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_results_dlq"], "sqs:GetQueueAttributes", RES_DLQ_ARN), "ALLOW", "core-api GetQueueAttributes results-dlq")
    check(evaluate_with_resource_policy(core, sqs_pols["analysis_requests_dlq"], "sqs:ReceiveMessage", REQ_DLQ_ARN), "IMPLICIT_DENY", "core-api ReceiveMessage requests-dlq denied")
    check(evaluate_policy_set(core, "sqs:CreateQueue", REQ_QUEUE_ARN), "IMPLICIT_DENY", "core-api CreateQueue denied")

    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_requests"], "sqs:GetQueueUrl", REQ_QUEUE_ARN), "ALLOW", "worker GetQueueUrl analysis-requests")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_results"], "sqs:GetQueueUrl", RES_QUEUE_ARN), "ALLOW", "worker GetQueueUrl analysis-results")
    for act in ("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility"):
        check(evaluate_with_resource_policy(worker, sqs_pols["analysis_requests"], act, REQ_QUEUE_ARN), "ALLOW", f"worker {act} analysis-requests")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_requests"], "sqs:SendMessage", REQ_QUEUE_ARN), "IMPLICIT_DENY", "worker SendMessage analysis-requests denied")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_results"], "sqs:SendMessage", RES_QUEUE_ARN), "ALLOW", "worker SendMessage analysis-results")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_results"], "sqs:ReceiveMessage", RES_QUEUE_ARN), "IMPLICIT_DENY", "worker ReceiveMessage analysis-results denied")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_requests_dlq"], "sqs:GetQueueAttributes", REQ_DLQ_ARN), "IMPLICIT_DENY", "worker requests-dlq denied")
    check(evaluate_with_resource_policy(worker, sqs_pols["analysis_results_dlq"], "sqs:GetQueueAttributes", RES_DLQ_ARN), "IMPLICIT_DENY", "worker results-dlq denied")

    # --- 6. Per-service Secrets Manager execution-role isolation ---
    assert set(exec_pols.keys()) == {"core-api", "keycloak", "db-init", "demo-runner"}
    check(evaluate_policy_set([exec_pols["core-api"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_owner"]), "ALLOW", "core-api exec reads db_owner")
    check(evaluate_policy_set([exec_pols["core-api"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_app"]), "ALLOW", "core-api exec reads db_app")
    check(evaluate_policy_set([exec_pols["core-api"]], "secretsmanager:GetSecretValue", SECRET_ARNS["ses_smtp"]), "ALLOW", "core-api exec reads ses_smtp")
    check(evaluate_policy_set([exec_pols["core-api"]], "secretsmanager:GetSecretValue", RDS_MASTER_SECRET_ARN), "IMPLICIT_DENY", "core-api exec denied RDS master secret")
    check(evaluate_policy_set([exec_pols["core-api"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_keycloak"]), "IMPLICIT_DENY", "core-api exec denied db_keycloak")

    check(evaluate_policy_set([exec_pols["keycloak"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_keycloak"]), "ALLOW", "keycloak exec reads db_keycloak")
    check(evaluate_policy_set([exec_pols["keycloak"]], "secretsmanager:GetSecretValue", SECRET_ARNS["keycloak_admin"]), "ALLOW", "keycloak exec reads keycloak_admin")
    check(evaluate_policy_set([exec_pols["keycloak"]], "secretsmanager:GetSecretValue", SECRET_ARNS["keycloak_clients"]), "ALLOW", "keycloak exec reads keycloak_clients")
    check(evaluate_policy_set([exec_pols["keycloak"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_owner"]), "IMPLICIT_DENY", "keycloak exec denied db_owner")
    check(evaluate_policy_set([exec_pols["keycloak"]], "secretsmanager:GetSecretValue", RDS_MASTER_SECRET_ARN), "IMPLICIT_DENY", "keycloak exec denied RDS master secret")

    check(evaluate_policy_set([exec_pols["db-init"]], "secretsmanager:GetSecretValue", RDS_MASTER_SECRET_ARN), "ALLOW", "db-init exec reads RDS master secret")
    check(evaluate_policy_set([exec_pols["db-init"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_owner"]), "ALLOW", "db-init exec reads db_owner")
    check(evaluate_policy_set([exec_pols["db-init"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_app"]), "ALLOW", "db-init exec reads db_app")
    check(evaluate_policy_set([exec_pols["db-init"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_keycloak"]), "ALLOW", "db-init exec reads db_keycloak")
    check(evaluate_policy_set([exec_pols["db-init"]], "secretsmanager:GetSecretValue", SECRET_ARNS["ses_smtp"]), "IMPLICIT_DENY", "db-init exec denied ses_smtp")

    check(evaluate_policy_set([exec_pols["demo-runner"]], "secretsmanager:GetSecretValue", SECRET_ARNS["keycloak_clients"]), "ALLOW", "demo-runner exec reads keycloak_clients")
    check(evaluate_policy_set([exec_pols["demo-runner"]], "secretsmanager:GetSecretValue", SECRET_ARNS["db_app"]), "IMPLICIT_DENY", "demo-runner exec denied db_app")

    # --- 7. Step 6 ADOT sidecar telemetry least-privilege matrix ---
    for role_name, role_policies in (("core-api", core), ("analytics-worker", worker)):
        check(evaluate_policy_set(role_policies, "cloudwatch:PutMetricData", "*"), "ALLOW", f"{role_name} cloudwatch:PutMetricData")
        check(evaluate_policy_set(role_policies, "xray:PutTraceSegments", "*"), "ALLOW", f"{role_name} xray:PutTraceSegments")
        check(evaluate_policy_set(role_policies, "xray:PutTelemetryRecords", "*"), "ALLOW", f"{role_name} xray:PutTelemetryRecords")
        check(evaluate_policy_set(role_policies, "cloudwatch:DeleteAlarms", "*"), "IMPLICIT_DENY", f"{role_name} cloudwatch:DeleteAlarms denied")
        check(evaluate_policy_set(role_policies, "xray:UpdateTraceSegmentDestination", "*"), "IMPLICIT_DENY", f"{role_name} xray:UpdateTraceSegmentDestination denied")
        check(evaluate_policy_set(role_policies, "logs:PutLogEvents", "*"), "IMPLICIT_DENY", f"{role_name} logs:PutLogEvents denied on task role")

    return checks


def run_oidc_assertions(oidc: dict[str, Any], app_bucket_pol: dict[str, Any]) -> int:
    checks = 0

    def check(actual: str, expected: str, label: str) -> None:
        nonlocal checks
        expect(actual, expected, label)
        checks += 1

    # --- 8. GitHub Actions OIDC trust policy + least-privilege plan-role boundaries ---
    trust_stmts = as_list(oidc["github_plan_assume"]["Statement"])
    assert len(trust_stmts) == 1
    trust_cond = trust_stmts[0]["Condition"]["StringEquals"]
    assert trust_cond["token.actions.githubusercontent.com:aud"] == "sts.amazonaws.com"
    assert trust_cond["token.actions.githubusercontent.com:sub"] == [
        "repo:cgsaxto/building-energy-ops:environment:terraform-plan"
    ]
    checks += 2

    plan_policies = [oidc["github_plan_state"], AWS_READONLY_MANAGED_MODEL]
    tfstate_pol = oidc["tfstate_bucket_policy"]
    state_obj = f"{TFSTATE_BUCKET_ARN}/demo/terraform.tfstate"
    lock_obj = f"{TFSTATE_BUCKET_ARN}/demo/terraform.tfstate.tflock"
    report_obj = f"{BUCKET_ARN}/reports/EN-2026-0001/ver-1/sha256.pdf"

    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:ListBucket", TFSTATE_BUCKET_ARN), "ALLOW", "github-plan ListBucket tfstate")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:GetObject", state_obj), "ALLOW", "github-plan GetObject tfstate")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:GetObject", state_obj, {"aws:SecureTransport": "false"}), "EXPLICIT_DENY", "github-plan non-TLS tfstate denied")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:PutObject", lock_obj), "ALLOW", "github-plan PutObject *.tflock")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:DeleteObject", lock_obj), "ALLOW", "github-plan DeleteObject *.tflock")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:PutObject", state_obj), "IMPLICIT_DENY", "github-plan PutObject *.tfstate denied")
    check(evaluate_with_resource_policy(plan_policies, tfstate_pol, "s3:DeleteObject", state_obj), "IMPLICIT_DENY", "github-plan DeleteObject *.tfstate denied")

    # Data-plane protection: explicit Deny overrides AWS ReadOnlyAccess s3:Get* on app bucket and RDS logs/secrets
    check(evaluate_with_resource_policy(plan_policies, app_bucket_pol, "s3:GetObject", report_obj), "EXPLICIT_DENY", "github-plan GetObject app reports/* denied despite ReadOnlyAccess")
    check(evaluate_with_resource_policy(plan_policies, app_bucket_pol, "s3:GetObjectVersion", report_obj), "EXPLICIT_DENY", "github-plan GetObjectVersion app reports/* denied despite ReadOnlyAccess")
    check(evaluate_with_resource_policy(plan_policies, app_bucket_pol, "s3:GetBucketVersioning", BUCKET_ARN), "ALLOW", "github-plan GetBucketVersioning app bucket allowed for plan refresh")
    check(evaluate_policy_set(plan_policies, "secretsmanager:GetSecretValue", SECRET_ARNS["db_owner"]), "EXPLICIT_DENY", "github-plan GetSecretValue denied")
    check(evaluate_policy_set(plan_policies, "rds:DownloadDBLogFilePortion", RDS_INSTANCE_ARN), "EXPLICIT_DENY", "github-plan DownloadDBLogFilePortion denied despite ReadOnlyAccess")

    # Scoped KMS decryption strictly via S3 for tfstate bucket (both Bucket Key and object ARN contexts)
    tfstate_kms_bucket_ctx = {
        "kms:ViaService": "s3.eu-west-1.amazonaws.com",
        "kms:EncryptionContext:aws:s3:arn": TFSTATE_BUCKET_ARN,
    }
    tfstate_kms_obj_ctx = {
        "kms:ViaService": "s3.eu-west-1.amazonaws.com",
        "kms:EncryptionContext:aws:s3:arn": state_obj,
    }
    app_kms_ctx = {
        "kms:ViaService": "s3.eu-west-1.amazonaws.com",
        "kms:EncryptionContext:aws:s3:arn": BUCKET_ARN,
    }
    secrets_kms_ctx = {
        "kms:ViaService": "secretsmanager.eu-west-1.amazonaws.com",
        "kms:EncryptionContext:aws:s3:arn": TFSTATE_BUCKET_ARN,
    }
    check(evaluate_policy_set(plan_policies, "kms:Decrypt", KMS_KEY_ARN, tfstate_kms_bucket_ctx), "ALLOW", "github-plan kms:Decrypt tfstate (Bucket Key)")
    check(evaluate_policy_set(plan_policies, "kms:GenerateDataKey", KMS_KEY_ARN, tfstate_kms_obj_ctx), "ALLOW", "github-plan kms:GenerateDataKey tfstate (object ARN)")
    check(evaluate_policy_set(plan_policies, "kms:Decrypt", KMS_KEY_ARN, app_kms_ctx), "IMPLICIT_DENY", "github-plan kms:Decrypt app bucket denied")
    check(evaluate_policy_set(plan_policies, "kms:Decrypt", KMS_KEY_ARN, secrets_kms_ctx), "IMPLICIT_DENY", "github-plan kms:Decrypt via Secrets Manager denied")
    check(evaluate_policy_set(plan_policies, "kms:DescribeKey", KMS_KEY_ARN), "ALLOW", "github-plan kms:DescribeKey")

    # Mutation / apply actions strictly denied
    check(evaluate_policy_set(plan_policies, "ec2:CreateVpc", "*"), "IMPLICIT_DENY", "github-plan ec2:CreateVpc denied")
    check(evaluate_policy_set(plan_policies, "ecs:UpdateService", "*"), "IMPLICIT_DENY", "github-plan ecs:UpdateService denied")
    check(evaluate_policy_set(plan_policies, "s3:DeleteBucket", BUCKET_ARN), "IMPLICIT_DENY", "github-plan s3:DeleteBucket denied")
    return checks


def main() -> int:
    parser = argparse.ArgumentParser(description="Offline AWS IAM policy semantics test for demo and persistent stacks.")
    parser.add_argument(
        "--demo-dir",
        type=Path,
        default=Path(__file__).resolve().parent.parent / "demo",
        help="Path to infra/terraform/demo",
    )
    parser.add_argument(
        "--persistent-dir",
        type=Path,
        default=Path(__file__).resolve().parent.parent / "persistent",
        help="Path to infra/terraform/persistent",
    )
    parser.add_argument(
        "--from-json",
        type=Path,
        default=None,
        help="Optional pre-captured demo `terraform test -verbose -json` output file",
    )
    args = parser.parse_args()

    policies = load_rendered_policies(args.demo_dir, args.from_json)
    total = run_assertions(policies)
    if args.from_json is None:
        oidc = load_persistent_oidc_policies(args.persistent_dir)
        total += run_oidc_assertions(oidc, policies["s3_bucket_policy"])
    print(f"PASS: IAM policy semantics evaluator verified {total} decision checks (incl. S3 404/403 mutations & OIDC plan-role boundaries)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
