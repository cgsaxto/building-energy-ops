"""Replays generated files into a running core-api, in delivery order (``make demo``).

Uploads go through the public import API as the ``meter-ingestion`` machine client, with ``sourceAsOf`` set
to the file's delivery time, so the platform sees the same sequence a real meter-data provider would produce.
Standard library only.
"""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

DEFAULT_API = "http://localhost:8080"
DEFAULT_KEYCLOAK_URL = "http://localhost:8180"
DEFAULT_REALM = "energyops"


def token_url_for(keycloak_url: str = DEFAULT_KEYCLOAK_URL, realm: str = DEFAULT_REALM) -> str:
    return f"{keycloak_url.rstrip('/')}/realms/{realm}/protocol/openid-connect/token"


@dataclass
class Target:
    api: str = DEFAULT_API
    token_url: str = token_url_for()
    client_id: str = "meter-ingestion"
    client_secret: str = "meter-ingestion-dev-secret"


def multipart(fields: dict[str, str], filename: str, content: bytes) -> tuple[bytes, str]:
    boundary = f"----simulator{uuid.uuid4().hex}"
    parts = []
    for name, value in fields.items():
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode())
    parts.append(
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        f"Content-Type: text/csv\r\n\r\n".encode()
        + content
        + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode())
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


class Uploader:
    def __init__(self, target: Target, attempts: int = 4):
        self.target = target
        self.attempts = attempts
        self._token: str | None = None
        self._token_expires = 0.0

    def token(self) -> str:
        if self._token is None or time.monotonic() > self._token_expires:
            body = urllib.parse.urlencode(
                {
                    "grant_type": "client_credentials",
                    "client_id": self.target.client_id,
                    "client_secret": self.target.client_secret,
                    "scope": "readings:write",
                }
            ).encode()
            with urllib.request.urlopen(urllib.request.Request(self.target.token_url, data=body), timeout=30) as r:
                payload = json.load(r)
            self._token = payload["access_token"]
            self._token_expires = time.monotonic() + payload.get("expires_in", 300) - 30
        return self._token

    def upload(self, path: Path, source_as_of: str) -> tuple[int, dict]:
        body, content_type = multipart({"sourceAsOf": source_as_of}, path.name, path.read_bytes())
        for attempt in range(1, self.attempts + 1):
            request = urllib.request.Request(
                f"{self.target.api.rstrip('/')}/api/v1/imports",
                data=body,
                method="POST",
                headers={"Content-Type": content_type, "Authorization": f"Bearer {self.token()}"},
            )
            try:
                with urllib.request.urlopen(request, timeout=60) as r:
                    return r.status, json.load(r)
            except urllib.error.HTTPError as e:
                if e.code == 401:
                    self._token = None
                elif e.code < 500 or attempt == self.attempts:
                    raise
            except OSError:
                if attempt == self.attempts:
                    raise
            time.sleep(attempt)
        raise AssertionError("unreachable")


def replay(
    folder: Path,
    uploader: Uploader,
    until: str | None = None,
    interval: float = 0.0,
    log: Callable[[str], None] = print,
    after: str | None = None,
) -> int:
    """Uploads every file delivered after ``after`` and at or before ``until`` (ISO instants); returns how many
    were sent. ``after`` resumes a replay that stopped at a checkpoint."""
    manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    sent = 0
    for f in manifest["files"]:
        if after and f["deliver_at"] <= after:
            continue
        if until and f["deliver_at"] > until:
            break
        status, batch = uploader.upload(folder / f["path"], f["deliver_at"])
        sent += 1
        log(f"{f['deliver_at']}  {f['path']:<40} -> {status} {batch.get('status')} {batch.get('id')}")
        if interval:
            time.sleep(interval)
    return sent
