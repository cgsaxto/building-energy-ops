package io.github.cgsaxto.energyops.analysis.internal;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.Kind;
import io.micrometer.observation.transport.SenderContext;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.AnalysisRequested;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * The outbox relay of ADR-0017: {@link AnalysisRequested} → {@code analysis-requests}. The listener runs through
 * Spring Modulith's Event Publication Registry, so the publication is marked complete only when this method
 * returns, i.e. after SQS accepted the message. A failure leaves it incomplete for resubmission; a crash after
 * the send produces a duplicate message, which downstream idempotency absorbs (ADR-0005).
 * <p>
 * The send is a producer span whose context travels in the message's {@code traceparent} attribute (W3C), outside
 * the body and its contract, so the worker's spans join the same trace (NFR-05). Spring Cloud AWS would do this
 * in {@code SqsTemplate}; this class uses the client directly.
 */
@Component
@EnableConfigurationProperties(PipelineProperties.class)
class AnalysisRequestRelay {

	private final SqsAsyncClient sqs;

	private final JsonMapper json;

	private final PipelineProperties properties;

	private final AnalysisFaults faults;

	private final ObservationRegistry observations;

	private final Map<String, String> queueUrls = new ConcurrentHashMap<>();

	AnalysisRequestRelay(SqsAsyncClient sqs, JsonMapper json, PipelineProperties properties,
			Optional<AnalysisFaults> faults, ObservationRegistry observations) {
		this.observations = observations;
		this.sqs = sqs;
		this.json = json;
		this.properties = properties;
		this.faults = faults.orElse(AnalysisFaults.NONE);
	}

	@ApplicationModuleListener
	void relay(AnalysisRequested event) {
		faults.beforeRequestSend(event.jobId());
		Map<String, Object> body = new LinkedHashMap<>(); // contracts/analysis/requested.schema.json
		body.put("job_id", event.jobId().toString());
		body.put("kind", event.kind());
		body.put("manifest_key", event.manifestKey());
		Map<String, MessageAttributeValue> attributes = new HashMap<>();
		attributes.put("job_id", text(event.jobId().toString()));
		SenderContext<Map<String, MessageAttributeValue>> context = new SenderContext<>(
				(carrier, key, value) -> carrier.put(key, text(value)), Kind.PRODUCER);
		context.setCarrier(attributes); // the tracer adds traceparent when the observation starts
		Observation.createNotStarted("energyops.analysis.request", () -> context, observations)
			.contextualName(properties.requestQueue() + " send")
			.lowCardinalityKeyValue("messaging.system", "aws_sqs")
			.lowCardinalityKeyValue("messaging.destination.name", properties.requestQueue())
			.lowCardinalityKeyValue("energyops.job.kind", event.kind())
			.highCardinalityKeyValue("energyops.job.id", event.jobId().toString())
			.observe(() -> {
				sqs.sendMessage(r -> r.queueUrl(queueUrl(properties.requestQueue()))
					.messageBody(json.writeValueAsString(body))
					.messageAttributes(attributes))
					.join();
			});
		faults.afterRequestSend(event.jobId());
	}

	private static MessageAttributeValue text(String value) {
		return MessageAttributeValue.builder().dataType("String").stringValue(value).build();
	}

	private String queueUrl(String name) {
		return queueUrls.computeIfAbsent(name, n -> sqs.getQueueUrl(r -> r.queueName(n)).join().queueUrl());
	}
}
