"""Traces for the analytics worker (NFR-05, docs/observability.md#traces).

core-api sends each request with its trace's context in the message attribute ``traceparent`` (W3C Trace
Context). The worker handles the request in a span of that trace, and sends its completion with its own
context, which core-api's results listener joins. Spans are exported over OTLP only where
``OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`` is set; elsewhere none are recorded, but the context still passes
through. Whether a trace is kept is decided where it starts, in core-api.
"""

from __future__ import annotations

import os
from collections.abc import Iterator, Mapping
from contextlib import contextmanager

from opentelemetry import trace
from opentelemetry.trace import Span, SpanKind
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator

ATTRIBUTES = ("traceparent", "tracestate")  # what the propagator reads and writes

_propagator = TraceContextTextMapPropagator()


def tracer() -> trace.Tracer:
    return trace.get_tracer("analytics")


def configure(service: str) -> None:
    """Exports spans in batches, from a background thread; the rest are sent when the process exits."""
    if not os.environ.get("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT"):
        return
    from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
    from opentelemetry.sdk.resources import Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    from analytics import __version__

    provider = TracerProvider(
        resource=Resource.create({"service.name": service, "service.version": __version__})
    )
    provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
    trace.set_tracer_provider(provider)


def outgoing() -> dict[str, str]:
    """The current context, as attributes for a message being sent; empty outside a trace."""
    carrier: dict[str, str] = {}
    _propagator.inject(carrier)
    return carrier


@contextmanager
def request(attributes: Mapping[str, str], kind: str, job_id: str | None) -> Iterator[Span]:
    """The span of one request, in the trace its message names (its own trace if it names none)."""
    with tracer().start_as_current_span(
        "analysis request",
        context=_propagator.extract(attributes),
        kind=SpanKind.CONSUMER,
        attributes={
            "messaging.system": "aws_sqs",
            "energyops.job.kind": kind,
            "energyops.job.id": job_id or "",
        },
    ) as span:
        yield span


def ids() -> dict[str, str]:
    """The active span's ids as core-api logs them, for a log line; empty outside a trace."""
    context = trace.get_current_span().get_span_context()
    if not context.is_valid:
        return {}
    return {
        "traceId": trace.format_trace_id(context.trace_id),
        "spanId": trace.format_span_id(context.span_id),
    }
