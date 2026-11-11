"""Reads ``extract.csv.gz`` and checks it against the column contract (ADR-0021)."""

from __future__ import annotations

import gzip
import hashlib
import io

import pandas as pd

from analytics import contracts


class ContractViolationError(ValueError):
    """The extract doesn't match contracts/analysis/extract-columns.json."""


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def read(data: bytes) -> pd.DataFrame:
    columns = contracts.extract_columns()
    names = [c["name"] for c in columns]
    frame = pd.read_csv(io.BytesIO(gzip.decompress(data)), dtype=str, keep_default_na=False)
    if list(frame.columns) != names:
        raise ContractViolationError(f"columns {list(frame.columns)} != contract {names}")
    for column in columns:
        name, kind, nullable = column["name"], column["type"], column.get("nullable", False)
        values = frame[name]
        missing = values.eq("")
        if missing.any() and not nullable:
            raise ContractViolationError(f"{name}: empty values but not nullable")
        present = values[~missing]
        if kind == "timestamp_utc":
            frame[name] = pd.to_datetime(values, utc=True, format="ISO8601")
        elif kind == "date":
            frame[name] = pd.to_datetime(values, format="%Y-%m-%d").dt.date
        elif kind == "integer":
            frame[name] = pd.to_numeric(values, downcast=None).astype("int64")
            if "minimum" in column and (frame[name] < column["minimum"]).any():
                raise ContractViolationError(f"{name}: below minimum")
            if "maximum" in column and (frame[name] > column["maximum"]).any():
                raise ContractViolationError(f"{name}: above maximum")
        elif kind == "decimal":
            frame[name] = pd.to_numeric(values.where(~missing), errors="raise").astype("float64")
        elif kind == "boolean":
            if not present.isin(["true", "false"]).all():
                raise ContractViolationError(f"{name}: booleans must be true/false")
            frame[name] = values.eq("true")
        elif kind == "enum":
            if not present.isin(column["values"]).all():
                raise ContractViolationError(f"{name}: values outside {column['values']}")
            frame[name] = values.where(~missing, None)
        else:
            raise ContractViolationError(f"{name}: unknown contract type {kind}")
    return frame


def complete(frame: pd.DataFrame) -> pd.Series:
    """Hours usable for modelling and metrics (docs/analytics.md §1): all intervals present, no data-quality
    finding, and a temperature to model with."""
    return (
        frame["intervals_present"].eq(frame["intervals_expected"])
        & ~frame["dq_flagged"]
        & frame["kwh"].notna()
        & frame["air_temp_c"].notna()
    )
