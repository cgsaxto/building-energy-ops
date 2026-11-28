"""The worker's Prometheus metrics (NFR-05): requests handled and how long they took, by kind and outcome, and
when it last polled its queue. core-api's metrics cover the pipeline from its side (docs/observability.md)."""

from __future__ import annotations

import json
import time

from prometheus_client import CollectorRegistry, Counter, Gauge, Histogram

KINDS = ("DETECTION", "VERIFICATION")
OUTCOMES = ("computed", "reused", "failed")


class WorkerMetrics:
    def __init__(self, registry: CollectorRegistry):
        self.jobs = Counter(
            "analytics_worker_jobs",
            "Analysis requests handled, by kind and outcome (failed: left on the queue for redelivery)",
            ["kind", "outcome"],
            registry=registry,
        )
        self.duration = Histogram(
            "analytics_worker_job_duration_seconds",
            "Time to handle one analysis request",
            ["kind", "outcome"],
            buckets=(0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 120, 300),
            registry=registry,
        )
        self.last_poll = Gauge(
            "analytics_worker_last_poll_timestamp_seconds",
            "When the worker last polled its request queue (Unix time); a stale value means a stuck worker",
            registry=registry,
        )
        for kind in KINDS:  # every series from start-up, at 0
            for outcome in OUTCOMES:
                self.jobs.labels(kind, outcome)
                self.duration.labels(kind, outcome)

    def polled(self) -> None:
        self.last_poll.set_to_current_time()

    def observe(self, kind: str, outcome: str, seconds: float) -> None:
        self.jobs.labels(kind, outcome).inc()
        self.duration.labels(kind, outcome).observe(seconds)


def kind_of(body: str) -> str:
    """The request's kind, or UNKNOWN for a body that isn't a request at all (it fails, and is counted)."""
    try:
        kind = json.loads(body).get("kind")
    except (ValueError, AttributeError):
        return "UNKNOWN"
    return kind if kind in KINDS else "UNKNOWN"


def job_id_of(body: str) -> str | None:
    """The request's job id, for the log lines about it; None for a body that isn't a request."""
    try:
        job_id = json.loads(body).get("job_id")
    except (ValueError, AttributeError):
        return None
    return job_id if isinstance(job_id, str) else None


class Stopwatch:
    def __init__(self):
        self._start = time.perf_counter()

    def seconds(self) -> float:
        return time.perf_counter() - self._start
