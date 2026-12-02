"""SQS worker for analysis jobs (ADR-0005).

For each request on ``analysis-requests``:

1. extend the message's visibility while working;
2. if ``jobs/{job_id}/results.json`` exists and its ``job_id`` and ``extract_sha256`` match the manifest,
   **reuse it**; otherwise compute and write it (a single PUT);
3. **always** send the completion message, even for a reused result;
4. delete the request **only after** the completion was sent.

A crash at any step makes the request reappear and the steps repeat: the worst case is a duplicate completion,
never a missing one. core-api applies results once per ``job_id``.

Storage and queues are ports, so the algorithm is tested with in-memory fakes, including simulated crashes.
Fault injection is a parameter of :func:`handle` that only tests pass; :func:`main` never sets it.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import signal
import subprocess
from collections.abc import Callable
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from types import ModuleType
from typing import Protocol

import jsonschema
from opentelemetry.trace import SpanKind, Status, StatusCode

from analytics import __version__, contracts, detection, logs, tracing, verification
from analytics.metrics import Stopwatch, WorkerMetrics, job_id_of, kind_of

log = logging.getLogger("analytics.worker")

VISIBILITY_SECONDS = 900  # matches analysis-requests' default (infra/compose/sqs/elasticmq.conf)
HEARTBEAT_FILE = "/tmp/analytics-worker.alive"  # touched every poll; the container healthcheck reads its age


class BlobStore(Protocol):
    def get(self, key: str) -> bytes | None: ...

    def put(self, key: str, data: bytes, content_type: str) -> None: ...


@dataclass(frozen=True)
class Message:
    body: str
    receipt: str
    attributes: dict[str, str] = field(default_factory=dict)  # the trace it belongs to (analytics.tracing)


class Queue(Protocol):
    def receive(self, wait_seconds: int) -> list[Message]: ...

    def send(self, body: str) -> None: ...

    def delete(self, receipt: str) -> None: ...

    def extend_visibility(self, receipt: str, seconds: int) -> None: ...


class Fault(Enum):
    """Test-only crash points (ADR-0005 failure scenarios)."""

    CRASH_AFTER_RESULT_WRITE = "crash_after_result_write"
    CRASH_AFTER_COMPLETION_SENT = "crash_after_completion_sent"


class SimulatedCrash(RuntimeError):  # noqa: N818 (a crash, not an error the code handles)
    pass


@dataclass(frozen=True)
class Kind:
    """What a request's ``kind`` means: its contracts and the module whose ``run`` computes it (looked up
    at call time, so tests can replace it)."""

    manifest_schema: str
    result_schema: str
    module: ModuleType

    def run(self, manifest: dict, data: bytes, model_version: str) -> dict:
        return self.module.run(manifest, data, model_version)


KINDS = {
    "DETECTION": Kind("manifest.schema.json", "result.schema.json", detection),
    "VERIFICATION": Kind(
        "verification-manifest.schema.json", "verification-result.schema.json", verification
    ),
}


class Outcome(Enum):
    COMPUTED = "computed"
    REUSED = "reused"


def result_key(job_id: str) -> str:
    return f"jobs/{job_id}/results.json"


def handle(
    message: Message,
    store: BlobStore,
    requests: Queue,
    results: Queue,
    model_version: str,
    fault: Fault | None = None,
) -> Outcome:
    """Processes one request. Raises on any failure, leaving the request on the queue for redelivery."""
    request = json.loads(message.body)
    contracts.validate(request, "requested.schema.json")
    requests.extend_visibility(message.receipt, VISIBILITY_SECONDS)

    manifest_bytes = store.get(request["manifest_key"])
    if manifest_bytes is None:
        raise FileNotFoundError(request["manifest_key"])
    manifest = json.loads(manifest_bytes)
    kind = KINDS[request["kind"]]
    contracts.validate(manifest, kind.manifest_schema)
    if manifest["job_id"] != request["job_id"]:
        raise ValueError("manifest belongs to another job")

    key = result_key(request["job_id"])
    existing = store.get(key)
    if existing is not None and _matches(existing, manifest, kind):
        body, outcome = existing, Outcome.REUSED
    else:
        span = tracing.tracer().start_as_current_span
        with span("read extract"):
            data = store.get(manifest["extract"]["object_key"])
        if data is None:
            raise FileNotFoundError(manifest["extract"]["object_key"])
        with span("compute"):
            body = encode(kind.run(manifest, data, model_version))
        with span("write result"):
            store.put(key, body, "application/json")
        outcome = Outcome.COMPUTED
    if fault is Fault.CRASH_AFTER_RESULT_WRITE:
        raise SimulatedCrash(fault.value)

    completion = {
        "job_id": request["job_id"],
        "result_key": key,
        "result_sha256": hashlib.sha256(body).hexdigest(),
    }
    contracts.validate(completion, "completed.schema.json")
    results.send(json.dumps(completion))
    if fault is Fault.CRASH_AFTER_COMPLETION_SENT:
        raise SimulatedCrash(fault.value)

    requests.delete(message.receipt)
    log.info("job %s %s", request["job_id"], outcome.value)
    return outcome


def encode(result: dict) -> bytes:
    """Strict JSON: NaN or Infinity raise here instead of reaching core-api, whose parser rejects them."""
    return json.dumps(result, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def _reject_constant(name: str) -> float:
    raise ValueError(f"non-standard JSON number {name}")


def _matches(existing: bytes, manifest: dict, kind: Kind) -> bool:
    """Reuses only a result core-api would accept; others (e.g. from an older version) are recomputed."""
    try:
        stored = json.loads(existing, parse_constant=_reject_constant)
        contracts.validate(stored, kind.result_schema)
    except (ValueError, jsonschema.ValidationError):
        return False
    return (
        stored.get("job_id") == manifest["job_id"]
        and stored.get("extract_sha256") == manifest["extract"]["sha256"]
    )


def model_version() -> str:
    sha = os.environ.get("GIT_SHA")
    if not sha:
        try:
            sha = subprocess.run(
                ["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True, timeout=5
            ).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            sha = "unknown"
    return f"analytics {__version__} ({sha})"


# --- AWS adapters ------------------------------------------------------------------------------------------


class S3Store:
    def __init__(self, client, bucket: str):
        self._s3, self._bucket = client, bucket

    def get(self, key: str) -> bytes | None:
        try:
            return self._s3.get_object(Bucket=self._bucket, Key=key)["Body"].read()
        except self._s3.exceptions.NoSuchKey:
            return None

    def put(self, key: str, data: bytes, content_type: str) -> None:
        self._s3.put_object(Bucket=self._bucket, Key=key, Body=data, ContentType=content_type)


class SqsQueue:
    """Messages carry their trace beside the body, in attributes: the contracts don't change."""

    def __init__(self, client, name: str):
        self._sqs = client
        self._name = name
        self._url = client.get_queue_url(QueueName=name)["QueueUrl"]

    def receive(self, wait_seconds: int) -> list[Message]:
        response = self._sqs.receive_message(
            QueueUrl=self._url,
            MaxNumberOfMessages=1,
            WaitTimeSeconds=wait_seconds,
            MessageAttributeNames=list(tracing.ATTRIBUTES),
        )
        return [
            Message(
                m["Body"],
                m["ReceiptHandle"],
                {
                    k: v["StringValue"]
                    for k, v in m.get("MessageAttributes", {}).items()
                    if "StringValue" in v
                },
            )
            for m in response.get("Messages", [])
        ]

    def send(self, body: str) -> None:
        with tracing.tracer().start_as_current_span(
            f"{self._name} send",
            kind=SpanKind.PRODUCER,
            attributes={"messaging.system": "aws_sqs", "messaging.destination.name": self._name},
        ):
            self._sqs.send_message(
                QueueUrl=self._url,
                MessageBody=body,
                MessageAttributes={
                    k: {"DataType": "String", "StringValue": v} for k, v in tracing.outgoing().items()
                },
            )

    def delete(self, receipt: str) -> None:
        self._sqs.delete_message(QueueUrl=self._url, ReceiptHandle=receipt)

    def extend_visibility(self, receipt: str, seconds: int) -> None:
        self._sqs.change_message_visibility(
            QueueUrl=self._url, ReceiptHandle=receipt, VisibilityTimeout=seconds
        )


def install_stop_signals() -> Callable[[], bool]:
    """Installs SIGTERM/SIGINT handlers and returns a predicate that turns False once a stop is requested."""
    running = True

    def stop(*_) -> None:
        nonlocal running
        running = False

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    return lambda: running


def run_loop(
    store: BlobStore,
    requests: Queue,
    results: Queue,
    version: str,
    metrics: WorkerMetrics,
    heartbeat: Path,
    should_run: Callable[[], bool],
    wait_seconds: int = 10,
) -> None:
    """Long-polls requests until ``should_run`` turns False, finishing any in-flight message first."""
    while should_run():
        heartbeat.touch()
        metrics.polled()
        for message in requests.receive(wait_seconds=wait_seconds):
            process(message, store, requests, results, version, metrics)


def main() -> None:
    """Long-polls analysis-requests until SIGTERM. Endpoints come from the standard AWS environment
    (``AWS_ENDPOINT_URL_S3``/``_SQS`` for S3Mock and ElasticMQ locally)."""
    import boto3
    import prometheus_client
    from botocore.config import Config

    logs.configure("analytics-worker")
    tracing.configure("analytics-worker")
    region = os.environ.get("AWS_REGION", "eu-west-1")
    s3 = boto3.client("s3", region_name=region, config=Config(s3={"addressing_style": "path"}))
    sqs = boto3.client("sqs", region_name=region)
    store = S3Store(s3, os.environ.get("ANALYTICS_BUCKET", "energyops"))
    requests = SqsQueue(sqs, os.environ.get("ANALYTICS_REQUEST_QUEUE", "analysis-requests"))
    results = SqsQueue(sqs, os.environ.get("ANALYTICS_RESULT_QUEUE", "analysis-results"))
    version = model_version()
    should_run = install_stop_signals()
    metrics = WorkerMetrics(prometheus_client.REGISTRY)
    prometheus_client.start_http_server(int(os.environ.get("ANALYTICS_METRICS_PORT", "9100")))
    log.info("worker started, %s", version)
    heartbeat = Path(os.environ.get("ANALYTICS_HEARTBEAT_FILE", HEARTBEAT_FILE))
    run_loop(store, requests, results, version, metrics, heartbeat, should_run)


def process(
    message: Message,
    store: BlobStore,
    requests: Queue,
    results: Queue,
    model_version: str,
    metrics: WorkerMetrics,
) -> None:
    """Handles one request and counts it. A failure is logged and counted; the request stays on the queue."""
    kind, job_id, watch = kind_of(message.body), job_id_of(message.body), Stopwatch()
    with logs.job(job_id), tracing.request(message.attributes, kind, job_id) as span:
        try:
            outcome = handle(message, store, requests, results, model_version).value
        except Exception as e:
            outcome = "failed"
            span.record_exception(e)
            span.set_status(Status(StatusCode.ERROR, type(e).__name__))
            log.exception("job failed; the request stays on the queue and is retried")
        span.set_attribute("energyops.job.outcome", outcome)
        metrics.observe(kind, outcome, watch.seconds())
