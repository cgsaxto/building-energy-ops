"""JSON logs in core-api's ECS shape, carrying the job a line is about (NFR-05)."""

import io
import json
import logging
import logging.config

from prometheus_client import CollectorRegistry

from analytics import logs, worker
from analytics.metrics import WorkerMetrics
from analytics.worker import Message


def _line(formatter: logging.Formatter, message: str = "hello", exc: bool = False) -> str:
    record = logging.LogRecord("analytics.worker", logging.WARNING, __file__, 1, message, None, None)
    if exc:
        try:
            raise ValueError("bad extract")
        except ValueError:
            import sys

            record.exc_info = sys.exc_info()
    return formatter.format(record)


def test_a_line_is_one_json_object_shaped_like_core_apis():
    line = json.loads(_line(logs.EcsFormatter("analytics-worker", "0.1.0", "local")))

    assert line["@timestamp"].endswith("Z")
    assert line["log"] == {"level": "WARNING", "logger": "analytics.worker"}
    assert line["service"] == {"name": "analytics-worker", "version": "0.1.0", "environment": "local"}
    assert line["message"] == "hello"
    assert line["ecs"] == {"version": "8.11"}
    assert "job" not in line and "error" not in line


def test_lines_inside_a_job_carry_its_id_and_only_those():
    formatter = logs.EcsFormatter("analytics-worker", "0.1.0", "local")
    with logs.job("0192a000-0000-7000-8000-00000000abcd"):
        inside = json.loads(_line(formatter))
    after = json.loads(_line(formatter))

    assert inside["job"] == {"id": "0192a000-0000-7000-8000-00000000abcd"}
    assert "job" not in after


def test_an_exception_has_its_type_message_and_stack_trace():
    line = json.loads(_line(logs.EcsFormatter("analytics", "0.1.0", "local"), exc=True))

    assert line["error"]["type"] == "ValueError"
    assert line["error"]["message"] == "bad extract"
    assert "Traceback" in line["error"]["stack_trace"]


def test_plain_text_unless_json_is_asked_for(monkeypatch):
    monkeypatch.delenv("ANALYTICS_LOG_FORMAT", raising=False)
    assert not isinstance(logs.formatter("analytics"), logs.EcsFormatter)
    monkeypatch.setenv("ANALYTICS_LOG_FORMAT", "json")
    assert isinstance(logs.formatter("analytics"), logs.EcsFormatter)


def test_uvicorns_loggers_use_the_same_format(monkeypatch):
    monkeypatch.setenv("ANALYTICS_LOG_FORMAT", "json")
    logging.config.dictConfig(logs.uvicorn_config("analytics"))
    handler = logging.getLogger("uvicorn.access").handlers[0]

    assert isinstance(handler.formatter, logs.EcsFormatter)
    quiet = logs.QuietHealthChecks()
    health = logging.LogRecord(
        "uvicorn.access", logging.INFO, "", 1, '127.0.0.1 - "GET /health HTTP/1.1" 200', None, None
    )
    other = logging.LogRecord(
        "uvicorn.access", logging.INFO, "", 1, '127.0.0.1 - "GET /docs HTTP/1.1" 200', None, None
    )
    assert not quiet.filter(health) and quiet.filter(other)


def test_the_workers_line_about_a_failed_job_carries_the_job(monkeypatch):
    stream = io.StringIO()
    handler = logging.StreamHandler(stream)
    handler.setFormatter(logs.EcsFormatter("analytics-worker", "0.1.0", "local"))
    logger = logging.getLogger("analytics.worker")
    logger.addHandler(handler)
    try:
        bad = Message(json.dumps({"job_id": "job-1", "kind": "DETECTION", "manifest_key": "missing"}), "r-1")
        worker.process(bad, _Store(), _Queue(), _Queue(), "test", WorkerMetrics(CollectorRegistry()))
    finally:
        logger.removeHandler(handler)

    line = json.loads(stream.getvalue().splitlines()[-1])
    assert line["job"] == {"id": "job-1"}
    assert line["log"]["level"] == "ERROR"
    assert line["error"]["type"]


class _Store:
    def get(self, key):
        return None

    def put(self, key, data, content_type):
        pass


class _Queue:
    def receive(self, wait_seconds):
        return []

    def send(self, body):
        pass

    def delete(self, receipt):
        pass

    def extend_visibility(self, receipt, seconds):
        pass
