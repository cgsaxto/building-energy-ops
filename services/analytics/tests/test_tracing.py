"""The worker's part of a trace (NFR-05): joined from the request, carried on by the completion."""

import io
import json
import logging

import pytest
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from opentelemetry.trace import SpanKind, StatusCode
from prometheus_client import CollectorRegistry
from test_worker import Queue, job  # noqa: F401 (job is a fixture)

from analytics import logs, tracing, worker
from analytics.metrics import WorkerMetrics
from analytics.worker import Message, SqsQueue

TRACE, CORE_API_SPAN = "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7"
TRACEPARENT = f"00-{TRACE}-{CORE_API_SPAN}-01"


class FakeSqs:
    """The calls SqsQueue makes, on a boto3 client."""

    def __init__(self, messages=()):
        self.messages, self.received, self.sent = list(messages), {}, []

    def get_queue_url(self, QueueName):  # noqa: N803 (boto3's parameter names, here and below)
        return {"QueueUrl": f"http://sqs/{QueueName}"}

    def receive_message(self, **kwargs):
        self.received = kwargs
        return {"Messages": self.messages}

    def send_message(self, **kwargs):
        self.sent.append(kwargs)


@pytest.fixture
def spans(monkeypatch):
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    monkeypatch.setattr(tracing, "tracer", lambda: provider.get_tracer("test"))
    return lambda: {span.name: span for span in exporter.get_finished_spans()}


def _process(message, store, results):
    worker.process(message, store, Queue(), results, "test", WorkerMetrics(CollectorRegistry()))


def test_the_worker_joins_the_requests_trace_and_the_completion_carries_it_on(job, spans):  # noqa: F811
    store, request = job
    attributes = {"traceparent": {"DataType": "String", "StringValue": TRACEPARENT}}
    inbox = FakeSqs([{"Body": request.body, "ReceiptHandle": "r-1", "MessageAttributes": attributes}])
    outbox = FakeSqs()

    [message] = SqsQueue(inbox, "analysis-requests").receive(wait_seconds=0)
    _process(message, store, SqsQueue(outbox, "analysis-results"))

    assert inbox.received["MessageAttributeNames"] == [
        "traceparent",
        "tracestate",
    ]  # SQS omits them otherwise
    done = spans()
    assert {format(s.context.trace_id, "032x") for s in done.values()} == {TRACE}
    root = done["analysis request"]
    assert format(root.parent.span_id, "016x") == CORE_API_SPAN
    assert root.kind is SpanKind.CONSUMER
    assert root.attributes["energyops.job.kind"] == "DETECTION"
    assert root.attributes["energyops.job.outcome"] == "computed"
    for step in ("read extract", "compute", "write result", "analysis-results send"):
        assert done[step].parent.span_id == root.context.span_id, step

    [sent] = outbox.sent
    send = format(done["analysis-results send"].context.span_id, "016x")
    assert sent["MessageAttributes"]["traceparent"]["StringValue"] == f"00-{TRACE}-{send}-01"
    assert set(json.loads(sent["MessageBody"])) == {"job_id", "result_key", "result_sha256"}  # unchanged


def test_a_redelivered_request_whose_result_is_reused_computes_nothing(job, spans):  # noqa: F811
    store, request = job
    worker.handle(request, store, Queue(), Queue(), "test")
    before = len(spans())

    _process(request, store, Queue())

    assert before == 3  # read, compute and write, outside any request span
    assert spans()["analysis request"].attributes["energyops.job.outcome"] == "reused"
    reused = spans()["analysis request"].context.trace_id
    assert spans()["compute"].context.trace_id != reused


def test_a_failed_jobs_span_is_an_error_and_its_log_line_names_the_trace(job, spans):  # noqa: F811
    store, request = job
    store.objects.clear()  # the manifest is missing
    stream = io.StringIO()
    handler = logging.StreamHandler(stream)
    handler.setFormatter(logs.EcsFormatter("analytics-worker", "0.1.0", "local"))
    logging.getLogger("analytics.worker").addHandler(handler)
    try:
        _process(Message(request.body, "r-1", {"traceparent": TRACEPARENT}), store, Queue())
    finally:
        logging.getLogger("analytics.worker").removeHandler(handler)

    failed = spans()["analysis request"]
    assert failed.status.status_code is StatusCode.ERROR
    assert failed.attributes["energyops.job.outcome"] == "failed"
    assert [event.name for event in failed.events] == ["exception"]
    line = json.loads(stream.getvalue().splitlines()[-1])
    assert line["traceId"] == TRACE
    assert line["spanId"] == format(failed.context.span_id, "016x")


def test_without_an_exporter_the_trace_still_passes_through():
    with tracing.request({"traceparent": TRACEPARENT}, "DETECTION", "job-1"):
        assert tracing.outgoing()["traceparent"].split("-")[1] == TRACE
        assert tracing.ids()["traceId"] == TRACE
    assert tracing.outgoing() == {}
    assert tracing.ids() == {}


@pytest.mark.parametrize("attributes", [{}, {"traceparent": "not a traceparent"}])
def test_a_request_without_a_usable_trace_is_handled_in_one_of_its_own(job, spans, attributes):  # noqa: F811
    store, request = job
    results = Queue()

    _process(Message(request.body, "r-1", attributes), store, results)

    assert len(results.sent) == 1
    assert spans()["analysis request"].parent is None


def test_spans_are_only_exported_where_an_endpoint_is_set(monkeypatch):
    configured = []
    monkeypatch.setattr(tracing.trace, "set_tracer_provider", configured.append)
    monkeypatch.delenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", raising=False)
    tracing.configure("analytics-worker")
    assert configured == []

    monkeypatch.setenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://127.0.0.1:9/v1/traces")
    tracing.configure("analytics-worker")
    [provider] = configured
    assert provider.resource.attributes["service.name"] == "analytics-worker"
    provider.shutdown()
