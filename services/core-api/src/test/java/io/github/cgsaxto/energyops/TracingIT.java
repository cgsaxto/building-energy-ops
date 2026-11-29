package io.github.cgsaxto.energyops;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;

import io.github.cgsaxto.energyops.analysis.AnalysisRequested;
import io.github.cgsaxto.energyops.verification.VerificationTestSupport;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One trace across the analysis pipeline (NFR-05): out through the outbox's asynchronous relay into the SQS
 * message, and back in from the message the worker answers with. Spans are collected in memory, not exported.
 */
@TestPropertySource(properties = "management.opentelemetry.tracing.export.schedule-delay=100ms")
class TracingIT extends VerificationTestSupport {

	static final List<SpanData> SPANS = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		SpanExporter collectingExporter() {
			return new SpanExporter() {
				@Override
				public CompletableResultCode export(Collection<SpanData> spans) {
					SPANS.addAll(spans);
					return CompletableResultCode.ofSuccess();
				}

				@Override
				public CompletableResultCode flush() {
					return CompletableResultCode.ofSuccess();
				}

				@Override
				public CompletableResultCode shutdown() {
					return CompletableResultCode.ofSuccess();
				}
			};
		}
	}

	@Autowired
	ObservationRegistry observations;

	@Autowired
	Tracer tracer;

	@Autowired
	SqsAsyncClient sqs;

	@Test
	void theTraceThatRequestsAnAnalysisContinuesThroughTheOutboxIntoTheMessage() throws Exception {
		UUID job = UUID.randomUUID();
		String traceId = Observation.createNotStarted("test.request", observations).observe(() -> {
			tx.executeWithoutResult(s -> publisher
				.publishEvent(new AnalysisRequested(job, "DETECTION", "jobs/" + job + "/manifest.json")));
			return tracer.currentSpan().context().traceId();
		});

		Message message = awaitFound("the relayed request", () -> receive(job));

		assertThat(message.messageAttributes()).containsKey("job_id"); // as before
		String traceparent = message.messageAttributes().get("traceparent").stringValue();
		// Flags: 01 sampled, 02 random trace id (W3C Trace Context level 2); sampled is what the worker needs.
		assertThat(traceparent).matches("00-" + traceId + "-[0-9a-f]{16}-0[13]");
		SpanData send = awaitFound("the producer span", () -> SPANS.stream()
			.filter(s -> s.getTraceId().equals(traceId) && s.getName().equals("analysis-requests send"))
			.findFirst());
		assertThat(traceparent).contains(send.getSpanId()); // the worker's parent is the send, not the request
	}

	@Test
	void theResultsListenerJoinsTheTraceOfTheMessageItReceives() throws Exception {
		String traceId = UUID.randomUUID().toString().replace("-", "");
		String parent = "00f067aa0ba902b7";
		UUID unknown = UUID.randomUUID(); // a completion nobody asked for is dropped: no job needed here
		sqs.sendMessage(r -> r.queueUrl(queueUrl("analysis-results"))
			.messageBody("""
					{"job_id":"%s","result_key":"jobs/%s/results.json","result_sha256":"%s"}
					""".formatted(unknown, unknown, "0".repeat(64)))
			.messageAttributes(Map.of("traceparent", MessageAttributeValue.builder().dataType("String")
				.stringValue("00-" + traceId + "-" + parent + "-01").build())))
			.get();

		SpanData received = awaitFound("the listener's span", () -> SPANS.stream()
			.filter(s -> s.getTraceId().equals(traceId))
			.filter(s -> s.getParentSpanId().equals(parent))
			.findFirst());
		assertThat(received.getKind().name()).isEqualTo("CONSUMER");
	}

	@Test
	void anImportBatchStartsTheTraceOfTheAnalysisItSetsOff() throws Exception {
		UUID building = building("TRA-01", "10000001501");

		importDay(new Fixture(building, "10000001501", null), LocalDate.of(2026, 10, 3), 48); // a Saturday

		SpanData send = awaitFound("the detection request's span", () -> SPANS.stream()
			.filter(span -> span.getName().equals("analysis-requests send"))
			.filter(span -> jobsOf(building).contains(attribute(span, "energyops.job.id")))
			.findFirst());
		SpanData batch = awaitFound("the batch's span", () -> SPANS.stream()
			.filter(span -> span.getTraceId().equals(send.getTraceId()) && span.getName().equals("import batch"))
			.findFirst());
		assertThat(batch.getParentSpanId()).isEqualTo("0".repeat(16)); // the root
	}

	@Test
	void healthChecksLeaveNoSpansButRequestsDo() throws Exception {
		getManagement("/actuator/health");
		get("/api/v1/me", userToken("viewer"));

		awaitFound("the request's span", () -> SPANS.stream()
			.filter(span -> span.getName().contains("/api/v1/me"))
			.findFirst());
		assertThat(SPANS).noneMatch(span -> span.getAttributes().toString().contains("/actuator"));
		assertThat(SPANS).noneMatch(span -> span.getName().startsWith("task ") || span.getName().contains("security"));
	}

	private List<String> jobsOf(UUID building) {
		return jdbc.sql("SELECT id::text FROM analysis_job WHERE building_id = ?").param(building)
			.query(String.class).list();
	}

	private static String attribute(SpanData span, String key) {
		return String.valueOf(span.getAttributes().get(AttributeKey.stringKey(key)));
	}

	private String queueUrl(String queue) {
		return sqs.getQueueUrl(r -> r.queueName(queue)).join().queueUrl();
	}

	/** This job's request; other tests' messages become visible again straight away. */
	private Optional<Message> receive(UUID job) {
		for (Message m : sqs.receiveMessage(r -> r.queueUrl(queueUrl("analysis-requests")).maxNumberOfMessages(10)
			.visibilityTimeout(1).messageAttributeNames("All")).join().messages()) {
			if (m.body().contains(job.toString())) {
				sqs.deleteMessage(r -> r.queueUrl(queueUrl("analysis-requests")).receiptHandle(m.receiptHandle())).join();
				return Optional.of(m);
			}
		}
		return Optional.empty();
	}

	private static <T> T awaitFound(String what, Supplier<Optional<T>> attempt) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (System.nanoTime() < deadline) {
			Optional<T> found = attempt.get();
			if (found.isPresent()) {
				return found.get();
			}
			Thread.sleep(200);
		}
		throw new AssertionError("Timed out waiting for " + what);
	}
}
