"""ADR-0005 worker algorithm, including the crash scenarios, with in-memory S3 and SQS fakes."""

import hashlib
import json
import os
import signal

import pytest
from prometheus_client import CollectorRegistry
from test_detection import _extract, _rows

from analytics import contracts, extract, worker
from analytics.metrics import WorkerMetrics, kind_of
from analytics.worker import Fault, Message, Outcome, SimulatedCrash

JOB = "0192a000-0000-7000-8000-00000000abcd"


class Store:
    def __init__(self):
        self.objects: dict[str, bytes] = {}
        self.puts = 0

    def get(self, key):
        return self.objects.get(key)

    def put(self, key, data, content_type):
        self.objects[key] = data
        self.puts += 1


class Queue:
    def __init__(self):
        self.sent: list[str] = []
        self.deleted: list[str] = []
        self.extended: list[tuple[str, int]] = []

    def receive(self, wait_seconds):
        return []

    def send(self, body):
        self.sent.append(body)

    def delete(self, receipt):
        self.deleted.append(receipt)

    def extend_visibility(self, receipt, seconds):
        self.extended.append((receipt, seconds))


@pytest.fixture
def job():
    data = _extract("brightwater-oct-2026", "CRK-01")
    store = Store()
    store.objects[f"jobs/{JOB}/extract.csv.gz"] = data
    manifest = {
        "schema_version": 1,
        "job_id": JOB,
        "kind": "DETECTION",
        "building": {"code": "CRK-01", "timezone": "Europe/Dublin"},
        "training": {"from": "2026-08-08", "to": "2026-10-02"},
        "evaluation": {"from": "2026-10-03", "to": "2026-10-04"},
        "parameters": {
            "rel_threshold": 0.1,
            "abs_threshold_kwh": 15.0,
            "min_hours_above": 0,
            "min_consecutive_days": 2,
            "min_complete_share": 0.9,
            "min_training_weeks": 4,
        },
        "extract": {
            "object_key": f"jobs/{JOB}/extract.csv.gz",
            "sha256": extract.sha256(data),
            "rows": _rows(data),
        },
    }
    store.objects[f"jobs/{JOB}/manifest.json"] = json.dumps(manifest).encode()
    message = Message(
        json.dumps({"job_id": JOB, "kind": "DETECTION", "manifest_key": f"jobs/{JOB}/manifest.json"}),
        receipt="r-1",
    )
    return store, message


def completions(queue: Queue) -> list[dict]:
    return [json.loads(body) for body in queue.sent]


def test_normal_run_writes_result_sends_completion_then_deletes(job):
    store, message = job
    requests, results = Queue(), Queue()

    assert worker.handle(message, store, requests, results, "test") is Outcome.COMPUTED

    body = store.objects[f"jobs/{JOB}/results.json"]
    contracts.validate(json.loads(body), "result.schema.json")
    assert completions(results) == [
        {
            "job_id": JOB,
            "result_key": f"jobs/{JOB}/results.json",
            "result_sha256": hashlib.sha256(body).hexdigest(),
        }
    ]
    assert requests.deleted == ["r-1"]
    assert requests.extended == [("r-1", worker.VISIBILITY_SECONDS)]
    assert json.loads(body)["candidates"][0]["first_day"] == "2026-10-03"


def test_crash_after_writing_the_result_reuses_it_and_still_completes(job, monkeypatch):
    store, message = job
    requests, results = Queue(), Queue()

    with pytest.raises(SimulatedCrash):
        worker.handle(message, store, requests, results, "test", fault=Fault.CRASH_AFTER_RESULT_WRITE)
    assert results.sent == [] and requests.deleted == []  # nothing announced, request stays on the queue

    calls = []
    monkeypatch.setattr(worker.detection, "run", lambda *a, **k: calls.append(a) or pytest.fail("recomputed"))
    assert worker.handle(message, store, requests, results, "test") is Outcome.REUSED  # redelivery

    assert calls == [] and store.puts == 1
    assert len(results.sent) == 1 and requests.deleted == ["r-1"]


def test_crash_after_sending_completion_gives_a_duplicate_completion_not_a_missing_one(job):
    store, message = job
    requests, results = Queue(), Queue()

    with pytest.raises(SimulatedCrash):
        worker.handle(message, store, requests, results, "test", fault=Fault.CRASH_AFTER_COMPLETION_SENT)
    assert requests.deleted == []

    worker.handle(message, store, requests, results, "test")  # redelivery

    first, second = completions(results)
    assert first == second  # same job_id and result hash: core-api applies it once (ADR-0005)
    assert requests.deleted == ["r-1"]


def test_result_for_a_different_extract_is_recomputed(job):
    store, message = job
    store.objects[f"jobs/{JOB}/results.json"] = json.dumps(
        {"job_id": JOB, "extract_sha256": "0" * 64}
    ).encode()

    assert worker.handle(message, store, Queue(), Queue(), "test") is Outcome.COMPUTED


def test_stored_result_with_nan_is_recomputed_not_reused(job):
    # Found end to end: an earlier version wrote NaN bands, which Python's json accepts and core-api rejects.
    store, message = job
    worker.handle(message, store, Queue(), Queue(), "test")
    key = f"jobs/{JOB}/results.json"
    stored = json.loads(store.objects[key])
    stored["expected"][0]["lower_kwh"] = float("nan")
    store.objects[key] = json.dumps(stored).encode()

    assert worker.handle(message, store, Queue(), Queue(), "test") is Outcome.COMPUTED
    json.loads(store.objects[key], parse_constant=pytest.fail)  # rewritten as strict JSON


def test_a_nan_in_a_result_fails_the_job_instead_of_being_written(job, monkeypatch):
    store, message = job
    requests, results = Queue(), Queue()
    original = worker.detection.run

    def with_nan(*args):
        result = original(*args)
        result["expected"][0]["upper_kwh"] = float("nan")
        return result

    monkeypatch.setattr(worker.detection, "run", with_nan)
    with pytest.raises(ValueError):
        worker.handle(message, store, requests, results, "test")
    assert f"jobs/{JOB}/results.json" not in store.objects
    assert results.sent == [] and requests.deleted == []


def test_invalid_request_or_missing_manifest_leaves_the_request_on_the_queue(job):
    store, message = job
    requests, results = Queue(), Queue()
    bad = Message(json.dumps({"job_id": "not-a-uuid", "kind": "DETECTION", "manifest_key": "x"}), "r-2")
    missing = Message(
        json.dumps({"job_id": JOB, "kind": "DETECTION", "manifest_key": "jobs/none.json"}), "r-3"
    )

    for m in (bad, missing):
        with pytest.raises(Exception):  # noqa: B017 (any failure must leave the message for redelivery/DLQ)
            worker.handle(m, store, requests, results, "test")

    assert results.sent == [] and requests.deleted == []


def test_model_version_names_package_and_commit(monkeypatch):
    monkeypatch.setenv("GIT_SHA", "abc1234")
    assert worker.model_version().endswith("(abc1234)")


def _count(registry: CollectorRegistry, name: str, **labels) -> float:
    return registry.get_sample_value(name, labels) or 0.0


def test_handled_requests_are_counted_and_timed_by_kind_and_outcome(job):
    store, message = job
    registry = CollectorRegistry()
    metrics = WorkerMetrics(registry)
    jobs, timed = "analytics_worker_jobs_total", "analytics_worker_job_duration_seconds_count"
    assert _count(registry, jobs, kind="DETECTION", outcome="computed") == 0  # every series from start-up

    worker.process(message, store, Queue(), Queue(), "test", metrics)
    # Redelivered: the stored result is reused.
    worker.process(message, store, Queue(), Queue(), "test", metrics)

    assert _count(registry, jobs, kind="DETECTION", outcome="computed") == 1
    assert _count(registry, jobs, kind="DETECTION", outcome="reused") == 1
    assert _count(registry, timed, kind="DETECTION", outcome="computed") == 1


def test_a_failed_request_is_counted_and_left_on_the_queue(job):
    store, _ = job
    registry = CollectorRegistry()
    requests = Queue()
    bad = Message(json.dumps({"job_id": JOB, "kind": "VERIFICATION", "manifest_key": "missing"}), "r-1")

    worker.process(bad, store, requests, Queue(), "test", WorkerMetrics(registry))  # doesn't raise

    assert _count(registry, "analytics_worker_jobs_total", kind="VERIFICATION", outcome="failed") == 1
    assert requests.deleted == []


def test_an_unreadable_request_is_of_unknown_kind():
    assert kind_of("not json") == "UNKNOWN"
    assert kind_of('{"kind": "DETECTION"}') == "DETECTION"
    assert kind_of('{"kind": "SOMETHING_ELSE"}') == "UNKNOWN"


def test_sigterm_finishes_in_flight_job_and_exits_without_polling_again(job, tmp_path):
    store, first = job
    second = Message(first.body, receipt="r-2")
    pending = [first, second]
    polls = 0

    class DrainingQueue(Queue):
        def receive(self, wait_seconds):
            nonlocal polls
            polls += 1
            return [pending.pop(0)] if pending else []

    class SignalingStore(Store):
        def __init__(self, initial: dict[str, bytes]):
            super().__init__()
            self.objects = dict(initial)

        def put(self, key, data, content_type):
            # Simulate ECS scale-in sending SIGTERM while a job is actively running.
            os.kill(os.getpid(), signal.SIGTERM)
            super().put(key, data, content_type)

    requests, results = DrainingQueue(), Queue()
    signaling_store = SignalingStore(store.objects)
    registry = CollectorRegistry()
    heartbeat = tmp_path / "analytics-worker.alive"

    prev_term = signal.getsignal(signal.SIGTERM)
    prev_int = signal.getsignal(signal.SIGINT)
    try:
        should_run = worker.install_stop_signals()
        worker.run_loop(
            signaling_store,
            requests,
            results,
            "test",
            WorkerMetrics(registry),
            heartbeat,
            should_run,
            wait_seconds=0,
        )
    finally:
        signal.signal(signal.SIGTERM, prev_term)
        signal.signal(signal.SIGINT, prev_int)

    assert polls == 1
    assert f"jobs/{JOB}/results.json" in signaling_store.objects
    assert len(results.sent) == 1
    assert requests.deleted == ["r-1"]
    assert pending == [second]
    assert heartbeat.exists()
    assert _count(registry, "analytics_worker_jobs_total", kind="DETECTION", outcome="computed") == 1


def test_sqs_queue_receives_at_most_one_message_per_poll():
    captured: list[dict] = []

    class FakeSqsClient:
        def get_queue_url(self, QueueName):  # noqa: N803 (matches boto3 SQS parameter name)
            return {"QueueUrl": f"https://sqs.eu-west-1.amazonaws.com/123456789012/{QueueName}"}

        def receive_message(self, **kwargs):
            captured.append(kwargs)
            return {"Messages": []}

    queue = worker.SqsQueue(FakeSqsClient(), "analysis-requests")
    assert queue.receive(wait_seconds=10) == []
    assert len(captured) == 1
    assert captured[0]["MaxNumberOfMessages"] == 1
    assert captured[0]["WaitTimeSeconds"] == 10
