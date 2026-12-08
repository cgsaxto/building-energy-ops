"""Structured logging for the IoT edge ingestion bridge (ECS JSON when enabled, plain text otherwise)."""

from __future__ import annotations

import json
import logging
import os
import threading
import traceback
from datetime import UTC, datetime

PLAIN = "%(asctime)s %(levelname)s %(name)s %(message)s"


class EcsFormatter(logging.Formatter):
    def __init__(self, service: str, version: str, environment: str):
        super().__init__()
        self._service = {"name": service, "version": version, "environment": environment}

    def format(self, record: logging.LogRecord) -> str:
        line: dict[str, object] = {
            "@timestamp": datetime.fromtimestamp(record.created, UTC).isoformat().replace("+00:00", "Z"),
            "log": {"level": record.levelname, "logger": record.name},
            "process": {
                "pid": record.process,
                "thread": {"name": record.threadName or threading.current_thread().name},
            },
            "service": self._service,
            "message": record.getMessage(),
        }
        extra = getattr(record, "iot_fields", None)
        if isinstance(extra, dict):
            line["iot"] = extra
        if record.exc_info and record.exc_info[0] is not None:
            kind, value, tb = record.exc_info
            line["error"] = {
                "type": kind.__name__,
                "message": str(value),
                "stack_trace": "".join(traceback.format_exception(kind, value, tb)),
            }
        line["ecs"] = {"version": "8.11"}
        return json.dumps(line, ensure_ascii=False, default=str)


def json_enabled() -> bool:
    return os.environ.get("IOT_BRIDGE_LOG_FORMAT", "").lower() == "json"


def configure(service: str = "iot-bridge", level: int = logging.INFO) -> None:
    from iot_bridge import __version__

    handler = logging.StreamHandler()
    if json_enabled():
        handler.setFormatter(EcsFormatter(service, __version__, os.environ.get("ENVIRONMENT", "local")))
    else:
        handler.setFormatter(logging.Formatter(PLAIN))
    root = logging.getLogger()
    root.handlers[:] = [handler]
    root.setLevel(level)
