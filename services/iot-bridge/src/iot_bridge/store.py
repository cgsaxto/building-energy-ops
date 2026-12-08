"""Transactional SQLite WAL store for monotonic anti-replay state and durable reading spool."""

from __future__ import annotations

import sqlite3
import threading
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

from iot_bridge.envelope import format_iso_utc

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS device_state (
    device_id   TEXT PRIMARY KEY,
    last_seq    INTEGER NOT NULL CHECK (last_seq >= 0),
    updated_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS pending_readings (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id       TEXT NOT NULL,
    mprn            TEXT NOT NULL,
    interval_start  TEXT NOT NULL,
    kwh             TEXT NOT NULL,
    quality         TEXT NOT NULL,
    seq             INTEGER NOT NULL CHECK (seq >= 1),
    sent_at         TEXT NOT NULL,
    accepted_at     TEXT NOT NULL,
    flushed_at      TEXT,
    batch_id        TEXT,
    UNIQUE (device_id, seq)
);

CREATE INDEX IF NOT EXISTS pending_readings_unflushed_idx
    ON pending_readings (id) WHERE flushed_at IS NULL;
"""


@dataclass(frozen=True)
class VerifiedReading:
    device_id: str
    mprn: str
    interval_start: str
    kwh: str
    quality: str
    seq: int
    sent_at: str


@dataclass(frozen=True)
class PendingReading:
    id: int
    device_id: str
    mprn: str
    interval_start: str
    kwh: str
    quality: str
    seq: int
    sent_at: str


class BridgeStore:
    """Thread-safe SQLite WAL persistence for per-device monotonic ``seq`` and store-and-forward spooling."""

    def __init__(self, db_path: Path):
        self.db_path = db_path
        db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(str(db_path), isolation_level=None, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.execute("PRAGMA synchronous=FULL")
            self._conn.execute("PRAGMA busy_timeout=5000")
            self._conn.executescript(SCHEMA_SQL)

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def last_seq(self, device_id: str) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT last_seq FROM device_state WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            return int(row["last_seq"]) if row is not None else 0

    def accept_reading(self, reading: VerifiedReading, accepted_at: datetime) -> bool:
        """Atomically verifies ``reading.seq > last_seq``, advances ``device_state.last_seq``, and queues
        the reading in ``pending_readings``. Returns ``False`` if the packet is a replay or rollback."""
        now_str = format_iso_utc(accepted_at)
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                row = self._conn.execute(
                    "SELECT last_seq FROM device_state WHERE device_id = ?",
                    (reading.device_id,),
                ).fetchone()
                current_seq = int(row["last_seq"]) if row is not None else 0
                if reading.seq <= current_seq:
                    self._conn.execute("ROLLBACK")
                    return False

                self._conn.execute(
                    """
                    INSERT INTO device_state (device_id, last_seq, updated_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT(device_id) DO UPDATE SET
                        last_seq = excluded.last_seq,
                        updated_at = excluded.updated_at
                    """,
                    (reading.device_id, reading.seq, now_str),
                )
                self._conn.execute(
                    """
                    INSERT INTO pending_readings
                        (device_id, mprn, interval_start, kwh, quality, seq, sent_at, accepted_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        reading.device_id,
                        reading.mprn,
                        reading.interval_start,
                        reading.kwh,
                        reading.quality,
                        reading.seq,
                        reading.sent_at,
                        now_str,
                    ),
                )
                self._conn.execute("COMMIT")
                return True
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def fetch_pending(self, limit: int = 500) -> list[PendingReading]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT id, device_id, mprn, interval_start, kwh, quality, seq, sent_at
                FROM pending_readings
                WHERE flushed_at IS NULL
                ORDER BY id ASC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()
        return [
            PendingReading(
                id=int(r["id"]),
                device_id=str(r["device_id"]),
                mprn=str(r["mprn"]),
                interval_start=str(r["interval_start"]),
                kwh=str(r["kwh"]),
                quality=str(r["quality"]),
                seq=int(r["seq"]),
                sent_at=str(r["sent_at"]),
            )
            for r in rows
        ]

    def mark_flushed(self, reading_ids: Sequence[int], batch_id: str, flushed_at: datetime) -> None:
        if not reading_ids:
            return
        now_str = format_iso_utc(flushed_at)
        placeholders = ",".join("?" for _ in reading_ids)
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                self._conn.execute(
                    f"""
                    UPDATE pending_readings
                    SET flushed_at = ?, batch_id = ?
                    WHERE id IN ({placeholders}) AND flushed_at IS NULL
                    """,
                    (now_str, batch_id, *reading_ids),
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def pending_count(self) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT COUNT(*) AS n FROM pending_readings WHERE flushed_at IS NULL"
            ).fetchone()
            return int(row["n"])
