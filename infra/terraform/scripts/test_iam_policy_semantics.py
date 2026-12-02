#!/usr/bin/env python3
"""Offline AWS IAM + S3/SQS policy semantics evaluator for infra/terraform/demo/modules/data.

Extracts the ACTUAL rendered IAM, S3 bucket, and SQS queue policies directly from
`terraform test -filter=tests/data.tftest.hcl -verbose -json` (mock_provider, US$0 spend),
then evaluates AWS IAM decision logic (Explicit Deny > Explicit Allow > Implicit Deny),
resource-policy intersection (aws:SecureTransport), and S3's 404 NoSuchKey vs 403 AccessDenied
rule (bucket-level s3:ListBucket without s3:prefix condition).

Also runs mutation self-tests proving that removing ListBucket or adding an s3:prefix condition
causes missing-object GetObject to return 403 AccessDenied instead of 404 NoSuchKey.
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
KMS_KEY_ARN = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-000000000099"
OTHER_KMS_ARN = "arn:aws:kms:eu-west-1:123456789012:key/0192a000-0000-7000-8000-ffffffffffff"
REQ_QUEUE_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests"
REQ_DLQ_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-requests-dlq"
RES_QUEUE_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-results"
RES_DLQ_ARN = "arn:aws:sqs:eu-west-1:123456789012:analysis-results-dlq"
RDS_MASTER_SECRET_ARN = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:rds!db-0192a000-0000-7000-8000-000000000001-AbCdEf"
SECRET_ARNS = {
    "db_owner": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-owner-AAAAAA",
    "db_app": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/energyops-app-BBBBBB",
    "db_keycloak": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/db/keycloak-CCCCCC",
    "keycloak_admin": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/bootstrap-admin-DDDDDD",
    "keycloak_clients": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/keycloak/client-secrets-EEEEEE",
    "ses_smtp": "arn:aws:secretsmanager:eu-west-1:123456789012:secret:energyops-demo/ses/smtp-credentials-FFFFFF",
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
            resources = as_list(stmt.get("Resource", []))
            if not any(match_action(p, action) for p in actions):
                continue
            if not any(match_resource(r, resource) for r in resources):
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


def main() -> int:
    parser = argparse.ArgumentParser(description="Offline AWS IAM policy semantics test for modules/data.")
    parser.add_argument(
        "--demo-dir",
        type=Path,
        default=Path(__file__).resolve().parent.parent / "demo",
        help="Path to infra/terraform/demo",
    )
    parser.add_argument(
        "--from-json",
        type=Path,
        default=None,
        help="Optional pre-captured `terraform test -verbose -json` output file",
    )
    args = parser.parse_args()

    policies = load_rendered_policies(args.demo_dir, args.from_json)
    total = run_assertions(policies)
    print(f"PASS: IAM policy semantics evaluator verified {total} decision checks (incl. S3 404/403 mutation self-tests)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
