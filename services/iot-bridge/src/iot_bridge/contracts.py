"""Shared IoT telemetry envelope contract validation."""

from __future__ import annotations

import json
import os
from functools import cache
from pathlib import Path

import jsonschema


def contracts_dir() -> Path:
    """``IOT_BRIDGE_CONTRACTS_DIR`` in the container; the repo's ``contracts/iot`` in development."""
    configured = os.environ.get("IOT_BRIDGE_CONTRACTS_DIR")
    return Path(configured) if configured else Path(__file__).resolve().parents[4] / "contracts" / "iot"


@cache
def _load(name: str) -> dict:
    return json.loads((contracts_dir() / name).read_text(encoding="utf-8"))


def validate_envelope(document: dict) -> None:
    """Raises ``jsonschema.ValidationError`` if ``document`` violates the signed telemetry envelope schema."""
    jsonschema.validate(
        document,
        _load("telemetry-envelope.schema.json"),
        format_checker=jsonschema.FormatChecker(),
    )
