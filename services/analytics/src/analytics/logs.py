"""Logging for the analytics service and worker (NFR-05, docs/observability.md).

With ``ANALYTICS_LOG_FORMAT=json`` (Compose, AWS) every line is one JSON object shaped like core-api's
Elastic Common Schema logs: ``@timestamp``, ``log.level``, ``log.logger``, ``message``, ``service``,
``process``, and ``error`` for an exception. While the worker handles a job, its lines carry ``job.id``, as
core-api's do when it applies that job's result, so one job can be followed across both; they also carry
the trace's ``traceId`` and ``spanId``. Otherwise plain text, for tests and a terminal.
"""

from __future__ import annotations

import contextlib
import contextvars
import json
import logging
import os
import threading
import traceback
from collections.abc import Iterator
from datetime import UTC, datetime

from analytics import tracing

_job = contextvars.ContextVar[str | None]("job_id", default=None)

PLAIN = "%(asctime)s %(levelname)s %(name)s %(message)s"


class EcsFormatter(logging.Formatter):
    def __init__(self, service: str, version: str, environment: str):
        super().__init__()
        self._service = {"name": service, "version": version, "environment": environment}

    def format(self, record: logging.LogRecord) -> str:
        line: dict = {
            "@timestamp": datetime.fromtimestamp(record.created, UTC).isoformat().replace("+00:00", "Z"),
            "log": {"level": record.levelname, "logger": record.name},
            "process": {
                "pid": record.process,
                "thread": {"name": record.threadName or threading.current_thread().name},
            },
            "service": self._service,
            "message": record.getMessage(),
        }
        if job := _job.get():
            line["job"] = {"id": job}
        if record.exc_info and record.exc_info[0] is not None:
            kind, value, tb = record.exc_info
            line["error"] = {
                "type": kind.__name__,
                "message": str(value),
                "stack_trace": "".join(traceback.format_exception(kind, value, tb)),
            }
        line |= tracing.ids()
        line["ecs"] = {"version": "8.11"}
        return json.dumps(line, ensure_ascii=False, default=str)


def json_enabled() -> bool:
    return os.environ.get("ANALYTICS_LOG_FORMAT", "").lower() == "json"


def formatter(service: str) -> logging.Formatter:
    from analytics import __version__

    if not json_enabled():
        return logging.Formatter(PLAIN)
    return EcsFormatter(service, __version__, os.environ.get("ENVIRONMENT", "local"))


def configure(service: str, level: int = logging.INFO) -> None:
    """The root logger writes to stderr, as JSON or plain text (see the module docstring)."""
    handler = logging.StreamHandler()
    handler.setFormatter(formatter(service))
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level)


class QuietHealthChecks(logging.Filter):
    """Drops access lines for ``/health``: the container's health check calls it every few seconds."""

    def filter(self, record: logging.LogRecord) -> bool:
        return " /health " not in record.getMessage()


def uvicorn_config(service: str) -> dict:
    """uvicorn's own loggers (server and access) through the same formatter, without health-check noise."""
    return {
        "version": 1,
        "disable_existing_loggers": False,
        "formatters": {"main": {"()": formatter, "service": service}},
        "filters": {"health": {"()": QuietHealthChecks}},
        "handlers": {
            "main": {"class": "logging.StreamHandler", "formatter": "main"},
            "access": {"class": "logging.StreamHandler", "formatter": "main", "filters": ["health"]},
        },
        "loggers": {
            "uvicorn": {"handlers": ["main"], "level": "INFO", "propagate": False},
            "uvicorn.error": {"handlers": ["main"], "level": "INFO", "propagate": False},
            "uvicorn.access": {"handlers": ["access"], "level": "INFO", "propagate": False},
        },
        "root": {"handlers": ["main"], "level": "INFO"},
    }


@contextlib.contextmanager
def job(job_id: str | None) -> Iterator[None]:
    """Lines logged inside carry ``job.id``."""
    token = _job.set(job_id)
    try:
        yield
    finally:
        _job.reset(token)
