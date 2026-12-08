"""Prometheus metrics for the IoT edge ingestion bridge (NFR-05)."""

from __future__ import annotations

from prometheus_client import CollectorRegistry, Counter, Gauge

BATCH_OUTCOMES = ("accepted", "duplicate", "failed")


class BridgeMetrics:
    def __init__(self, registry: CollectorRegistry, reject_reasons: tuple[str, ...]):
        self.messages = Counter(
            "iot_bridge_messages",
            "MQTT telemetry frames processed by outcome and rejection reason",
            ["outcome", "reason"],
            registry=registry,
        )
        self.batches = Counter(
            "iot_bridge_batches_flushed",
            "Micro-batches flushed from the SQLite spool to core-api",
            ["outcome"],
            registry=registry,
        )
        self.pending = Gauge(
            "iot_bridge_pending_readings",
            "Verified readings currently buffered in the SQLite spool awaiting core-api upload",
            registry=registry,
        )
        self.mqtt_connected = Gauge(
            "iot_bridge_mqtt_connected",
            "1 while the bridge holds an active TLS 1.3 mTLS session to Mosquitto, 0 otherwise",
            registry=registry,
        )
        self.last_flush = Gauge(
            "iot_bridge_last_flush_timestamp_seconds",
            "Unix timestamp of the last successful spool flush to core-api",
            registry=registry,
        )

        # Pre-initialize series at 0 so Prometheus alerts and dashboards see explicit zeroes on startup.
        self.messages.labels(outcome="accepted", reason="none")
        for reason in reject_reasons:
            self.messages.labels(outcome="rejected", reason=reason)
        for outcome in BATCH_OUTCOMES:
            self.batches.labels(outcome=outcome)
        self.pending.set(0)
        self.mqtt_connected.set(0)

    def record_accepted(self) -> None:
        self.messages.labels(outcome="accepted", reason="none").inc()

    def record_rejected(self, reason: str) -> None:
        self.messages.labels(outcome="rejected", reason=reason).inc()

    def record_batch(self, outcome: str) -> None:
        self.batches.labels(outcome=outcome).inc()
        if outcome in ("accepted", "duplicate"):
            self.last_flush.set_to_current_time()

    def set_pending(self, count: int) -> None:
        self.pending.set(count)

    def set_mqtt_connected(self, connected: bool) -> None:
        self.mqtt_connected.set(1 if connected else 0)
