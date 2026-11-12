package io.github.cgsaxto.energyops.analysis.internal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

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
 */
@Component
@EnableConfigurationProperties(PipelineProperties.class)
class AnalysisRequestRelay {

	private final SqsAsyncClient sqs;

	private final JsonMapper json;

	private final PipelineProperties properties;

	private final AnalysisFaults faults;

	private final Map<String, String> queueUrls = new ConcurrentHashMap<>();

	AnalysisRequestRelay(SqsAsyncClient sqs, JsonMapper json, PipelineProperties properties,
			Optional<AnalysisFaults> faults) {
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
		sqs.sendMessage(r -> r.queueUrl(queueUrl(properties.requestQueue()))
			.messageBody(json.writeValueAsString(body))
			.messageAttributes(Map.of("job_id", MessageAttributeValue.builder().dataType("String")
				.stringValue(event.jobId().toString()).build())))
			.join();
		faults.afterRequestSend(event.jobId());
	}

	private String queueUrl(String name) {
		return queueUrls.computeIfAbsent(name, n -> sqs.getQueueUrl(r -> r.queueName(n)).join().queueUrl());
	}
}
