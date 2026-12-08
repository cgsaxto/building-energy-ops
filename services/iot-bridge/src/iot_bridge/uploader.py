"""Deterministic GENERIC CSV micro-batch builder and OIDC uploader for core-api /api/v1/imports."""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections.abc import Sequence
from dataclasses import dataclass

from iot_bridge.store import PendingReading


@dataclass(frozen=True)
class CoreApiTarget:
    api_url: str = "http://localhost:8080"
    token_url: str = "http://localhost:8180/realms/energyops/protocol/openid-connect/token"
    client_id: str = "iot-bridge"
    client_secret: str = "iot-bridge-dev-secret"
    timeout_seconds: float = 30.0


@dataclass(frozen=True)
class UploadOutcome:
    status_code: int
    batch_id: str
    duplicate: bool


def partition_non_conflicting(readings: Sequence[PendingReading]) -> list[list[PendingReading]]:
    """Splits ordered readings into chunks where each ``(mprn, interval_start)`` appears at most once.

    ``core-api``'s ``MeterFileParser`` rejects conflicting duplicate intervals within the same CSV file;
    splitting revisions into consecutive micro-batches lets ``RevisionPlanner`` (ADR-0006/0020) persist
    every revision in arrival order with its own explicit ``sourceAsOf``.
    """
    chunks: list[list[PendingReading]] = []
    current: list[PendingReading] = []
    seen_keys: set[tuple[str, str]] = set()
    for item in readings:
        key = (item.mprn, item.interval_start)
        if key in seen_keys:
            chunks.append(current)
            current = []
            seen_keys = set()
        current.append(item)
        seen_keys.add(key)
    if current:
        chunks.append(current)
    return chunks


def render_generic_csv(readings: Sequence[PendingReading]) -> tuple[bytes, str, str]:
    """Renders a deterministic ``GENERIC`` CSV payload, its ``sourceAsOf``, and a predictable filename.

    Sorting by ``(mprn, interval_start)`` guarantees identical retry bytes so ``core-api``'s
    SHA-256 + ``sourceAsOf`` ``ResendPolicy`` (ADR-0020) recognises retries as idempotent duplicates.
    """
    if not readings:
        raise ValueError("cannot render empty micro-batch")
    ordered = sorted(readings, key=lambda r: (r.mprn, r.interval_start, r.id))
    lines = ["mprn,interval_start,kwh,quality"]
    for row in ordered:
        lines.append(f"{row.mprn},{row.interval_start},{row.kwh},{row.quality}")
    csv_bytes = ("\n".join(lines) + "\n").encode("utf-8")
    source_as_of = max(r.sent_at for r in ordered)
    first_id = min(r.id for r in ordered)
    last_id = max(r.id for r in ordered)
    filename = f"iot-edge-batch-{first_id}-{last_id}.csv"
    return csv_bytes, source_as_of, filename


def _encode_multipart(fields: dict[str, str], filename: str, content: bytes) -> tuple[bytes, str]:
    boundary = f"----iotbridge{uuid.uuid4().hex}"
    parts: list[bytes] = []
    for name, value in fields.items():
        parts.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode()
        )
    parts.append(
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        f"Content-Type: text/csv\r\n\r\n".encode()
        + content
        + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode())
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


class CoreApiUploader:
    """Uploads verified micro-batches to ``POST /api/v1/imports`` using Keycloak client-credentials OIDC."""

    def __init__(self, target: CoreApiTarget, *, attempts: int = 3):
        self.target = target
        self.attempts = attempts
        self._token: str | None = None
        self._token_expires = 0.0

    def _fetch_token(self) -> str:
        if self._token is None or time.monotonic() >= self._token_expires:
            body = urllib.parse.urlencode(
                {
                    "grant_type": "client_credentials",
                    "client_id": self.target.client_id,
                    "client_secret": self.target.client_secret,
                    "scope": "readings:write",
                }
            ).encode("utf-8")
            req = urllib.request.Request(self.target.token_url, data=body, method="POST")
            with urllib.request.urlopen(req, timeout=self.target.timeout_seconds) as resp:
                payload = json.load(resp)
            self._token = str(payload["access_token"])
            self._token_expires = time.monotonic() + float(payload.get("expires_in", 300)) - 30.0
        return self._token

    def upload_readings(self, readings: Sequence[PendingReading]) -> UploadOutcome:
        csv_bytes, source_as_of, filename = render_generic_csv(readings)
        body, content_type = _encode_multipart({"sourceAsOf": source_as_of}, filename, csv_bytes)
        url = f"{self.target.api_url.rstrip('/')}/api/v1/imports"

        for attempt in range(1, self.attempts + 1):
            req = urllib.request.Request(
                url,
                data=body,
                method="POST",
                headers={
                    "Content-Type": content_type,
                    "Authorization": f"Bearer {self._fetch_token()}",
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=self.target.timeout_seconds) as resp:
                    data = json.load(resp)
                    return UploadOutcome(
                        status_code=resp.status,
                        batch_id=str(data["id"]),
                        duplicate=(resp.status == 200),
                    )
            except urllib.error.HTTPError as exc:
                if exc.code == 401 and attempt < self.attempts:
                    self._token = None
                    continue
                if exc.code < 500 or attempt == self.attempts:
                    raise
            except OSError:
                if attempt == self.attempts:
                    raise
            time.sleep(min(attempt, 3))
        raise AssertionError("unreachable")
