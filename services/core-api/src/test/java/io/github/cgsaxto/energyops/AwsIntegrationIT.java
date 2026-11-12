package io.github.cgsaxto.energyops;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import io.awspring.cloud.s3.S3Resource;
import io.awspring.cloud.s3.S3Template;
import io.awspring.cloud.sqs.operations.SqsTemplate;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the Spring Boot 4.1 / Spring Cloud AWS 4.2 combination works against the local emulators
 * (ADR-0002, ADR-0016), and that the queues match ADR-0005 (dead-letter queues, 5 receives).
 */
class AwsIntegrationIT extends IntegrationTestSupport {

	@Autowired
	SqsTemplate sqs;

	@Autowired
	SqsAsyncClient sqsClient;

	@Autowired
	S3Template s3;

	@Test
	void sendsAndReceivesAJobMessage() throws Exception {
		// A queue of its own: analysis-requests also carries real job requests from other tests' imports.
		sqsClient.createQueue(r -> r.queueName("it-aws-smoke")).get();
		sqs.send(to -> to.queue("it-aws-smoke").payload("{\"job_id\":\"phase-1-smoke\"}"));

		Optional<Message<String>> received = sqs.receive(from -> from.queue("it-aws-smoke")
			.pollTimeout(Duration.ofSeconds(5)), String.class);

		assertThat(received).isPresent();
		assertThat(received.get().getPayload()).contains("phase-1-smoke");
	}

	@Test
	void workQueuesHaveDeadLetterQueues() throws Exception {
		for (String queue : new String[] { "analysis-requests", "analysis-results" }) {
			String url = sqsClient.getQueueUrl(r -> r.queueName(queue)).get().queueUrl();
			Map<QueueAttributeName, String> attributes = sqsClient
				.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.REDRIVE_POLICY))
				.get()
				.attributes();

			assertThat(attributes.get(QueueAttributeName.REDRIVE_POLICY))
				.contains(queue + "-dlq")
				.contains("\"maxReceiveCount\":5");
		}
	}

	@Test
	void storesAndReadsAnObject() throws Exception {
		byte[] content = "MPRN,Read Value\n10000000001,0.42\n".getBytes(StandardCharsets.UTF_8);
		// Not under meter-drop/: the import pipeline scans that prefix, and other tests share this bucket.
		s3.upload(BUCKET, "it/aws-smoke.csv", new ByteArrayInputStream(content));

		S3Resource resource = s3.download(BUCKET, "it/aws-smoke.csv");

		assertThat(resource.getContentAsByteArray()).isEqualTo(content);
	}
}
