"""Shared contracts with core-api (ADR-0021): extract columns, manifest, result and message schemas."""

from __future__ import annotations

import json
import os
from functools import cache
from pathlib import Path

import jsonschema


def contracts_dir() -> Path:
    """``ANALYTICS_CONTRACTS_DIR`` in the container; the repo's ``contracts/analysis`` in development."""
    configured = os.environ.get("ANALYTICS_CONTRACTS_DIR")
    return Path(configured) if configured else Path(__file__).resolve().parents[4] / "contracts" / "analysis"


@cache
def _load(name: str) -> dict:
    return json.loads((contracts_dir() / name).read_text(encoding="utf-8"))


def extract_columns() -> list[dict]:
    return _load("extract-columns.json")["columns"]


def validate(document: dict, schema: str) -> None:
    """Raises ``jsonschema.ValidationError`` if the document violates e.g. ``manifest.schema.json``."""
    jsonschema.validate(document, _load(schema), format_checker=jsonschema.FormatChecker())
