"""Reads ``extract.csv.gz`` and checks it against the column contract (ADR-0021).

Every value is parsed strictly by its contract type. A violation raises ``ContractViolationError`` naming the
column and the CSV line, rather than being coerced: ``1.5`` in an integer column is an error, not ``1``;
``+01:00`` offsets, ``nan`` and ``1e5`` are rejected; booleans are exactly ``true``/``false``.
"""

from __future__ import annotations

import csv
import datetime as dt
import gzip
import hashlib
import io
import re

import pandas as pd

from analytics import contracts

_PATTERNS = {
    "timestamp_utc": re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z"),
    "date": re.compile(r"\d{4}-\d{2}-\d{2}"),
    "integer": re.compile(r"-?\d+"),
    "decimal": re.compile(r"-?\d+(\.\d+)?"),
    "boolean": re.compile(r"true|false"),
}


class ContractViolationError(ValueError):
    """The extract or manifest doesn't match contracts/analysis (ADR-0021)."""


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def read(data: bytes, expected_rows: int | None = None) -> pd.DataFrame:
    """Parses and validates the extract; ``expected_rows`` is the manifest's ``extract.rows``."""
    columns = contracts.extract_columns()
    names = [c["name"] for c in columns]
    try:
        text = gzip.decompress(data).decode("utf-8")
    except (OSError, UnicodeDecodeError) as e:
        raise ContractViolationError(f"extract is not gzipped UTF-8: {e}") from e
    # csv, not pandas.read_csv: pandas silently turns the first column into an index when every row has one
    # field too many, shifting all values. Field counts are checked row by row instead.
    rows = list(csv.reader(io.StringIO(text)))
    header, body = (rows[0], rows[1:]) if rows else ([], [])
    if header != names:
        raise ContractViolationError(f"columns {header} != contract {names}")
    for number, row in enumerate(body, start=2):
        if len(row) != len(names):
            raise ContractViolationError(f"line {number}: {len(row)} fields, contract has {len(names)}")
    if expected_rows is not None and len(body) != expected_rows:
        raise ContractViolationError(f"manifest says {expected_rows} rows, extract has {len(body)}")
    raw = pd.DataFrame(body, columns=names, dtype=str)
    frame = pd.DataFrame(index=raw.index)
    for column in columns:
        frame[column["name"]] = _parse_column(raw[column["name"]], column)
    return frame


def _parse_column(values: pd.Series, column: dict) -> pd.Series:
    name, kind = column["name"], column["type"]
    missing = values.eq("")
    if missing.any() and not column.get("nullable", False):
        _fail(name, values.index[missing][0], "empty value in a non-nullable column")
    present = values[~missing]

    if kind == "enum":
        _check(name, present, present.isin(column["values"]), f"not one of {column['values']}")
        # object dtype keeps a real None for empty values (pandas' string dtype would turn it into NaN)
        return pd.Series([None if v == "" else v for v in values], index=values.index, dtype=object)
    if kind not in _PATTERNS:
        raise ContractViolationError(f"{name}: unknown contract type {kind}")
    _check(name, present, present.str.fullmatch(_PATTERNS[kind]), f"not a valid {kind}")

    if kind == "timestamp_utc":
        parsed = []
        for row, value in values.items():
            try:
                parsed.append(None if value == "" else dt.datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ"))
            except ValueError:
                _fail(name, row, f"invalid timestamp {value!r}")
        return pd.to_datetime(pd.Series(parsed, index=values.index, dtype=object)).dt.tz_localize("UTC")
    if kind == "date":
        parsed = []
        for row, value in values.items():
            try:
                parsed.append(None if value == "" else dt.date.fromisoformat(value))
            except ValueError:
                _fail(name, row, f"invalid date {value!r}")
        return pd.Series(parsed, index=values.index, dtype=object)
    if kind == "integer":
        if missing.any():
            _fail(name, values.index[missing][0], "nullable integers aren't supported")
        parsed = values.astype("int64")
        if "minimum" in column:
            _check(name, parsed, parsed.ge(column["minimum"]), f"below minimum {column['minimum']}")
        if "maximum" in column:
            _check(name, parsed, parsed.le(column["maximum"]), f"above maximum {column['maximum']}")
        return parsed
    if kind == "decimal":
        return pd.to_numeric(values.where(~missing)).astype("float64")
    return values.eq("true")  # boolean, already checked to be exactly true/false


def _check(name: str, values: pd.Series, ok: pd.Series, problem: str) -> None:
    bad = ~ok.fillna(False).astype(bool)
    if bad.any():
        row = values.index[bad][0]
        _fail(name, row, f"{problem}: {values[row]!r}")


def _fail(name: str, row: int, problem: str) -> None:
    # pandas row 0 is CSV line 2 (line 1 is the header).
    raise ContractViolationError(f"{name}, line {row + 2}: {problem}")


def complete(frame: pd.DataFrame) -> pd.Series:
    """Hours usable for modelling and metrics (docs/analytics.md §1): all intervals present, no data-quality
    finding, and a temperature to model with."""
    return (
        frame["intervals_present"].eq(frame["intervals_expected"])
        & ~frame["dq_flagged"]
        & frame["kwh"].notna()
        & frame["air_temp_c"].notna()
    )
