package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import io.github.cgsaxto.energyops.platform.AfterCommit;
import io.github.cgsaxto.energyops.platform.MetricsRefresher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

/**
 * Analysis pipeline metrics (NFR-05): job duration by kind and outcome, queued and stuck jobs (past the watchdog's
 * timeout, ADR-0005), the depth of {@code analysis-requests} (polling it every 30 s also keeps the SQS queue active
 * on AWS so CloudWatch metrics don't go idle after 6 h and delay worker scale-from-zero), and the depth of the two
 * dead-letter queues ({@code <queue>-dlq}, as in ElasticMQ's config and the Terraform).
 */
@Component
class AnalysisMetrics implements MetricsRefresher {

	private static final Logger log = LoggerFactory.getLogger(AnalysisMetrics.class);

	static final List<String> KINDS = List.of("DETECTION", "VERIFICATION");

	static final List<String> OUTCOMES = List.of("COMPLETED", "FAILED");

	private final JdbcClient jdbc;

	private final SqsAsyncClient sqs;

	private final PipelineProperties properties;

	private final Clock clock;

	private final Map<String, Timer> jobs = new LinkedHashMap<>();

	private final AtomicLong queued = new AtomicLong();

	private final AtomicLong stuck = new AtomicLong();

	private final AtomicLong requestQueueDepth = new AtomicLong();

	private final Map<String, AtomicLong> deadLetters = new LinkedHashMap<>();

	AnalysisMetrics(MeterRegistry registry, JdbcClient jdbc, SqsAsyncClient sqs, PipelineProperties properties,
			Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.sqs = sqs;
		this.properties = properties;
		this.clock = clock.orElse(Clock.systemUTC());
		for (String kind : KINDS) {
			for (String outcome : OUTCOMES) {
				jobs.put(kind + "/" + outcome, Timer.builder("energyops.analysis.job.duration")
					.description("An analysis job from created to its result applied, or to failed")
					.tags("kind", kind, "outcome", outcome)
					.register(registry));
			}
		}
		Gauge.builder("energyops.analysis.jobs.queued", queued, AtomicLong::get)
			.description("Analysis jobs waiting for a result")
			.register(registry);
		Gauge.builder("energyops.analysis.jobs.stuck", stuck, AtomicLong::get)
			.description("Queued analysis jobs with no result within the watchdog's timeout")
			.register(registry);
		Gauge.builder("energyops.sqs.queue.messages", requestQueueDepth, AtomicLong::get)
			.description("Messages in the analysis request queue (approximate, as SQS reports it)")
			.tag("queue", properties.requestQueue())
			.register(registry);
		for (String queue : List.of(properties.requestQueue() + "-dlq", properties.resultQueue() + "-dlq")) {
			AtomicLong depth = new AtomicLong();
			deadLetters.put(queue, depth);
			Gauge.builder("energyops.sqs.dlq.messages", depth, AtomicLong::get)
				.description("Messages in a dead-letter queue (approximate, as SQS reports it)")
				.tag("queue", queue)
				.register(registry);
		}
	}

	/** A job reached COMPLETED or FAILED; counted once its transaction commits. */
	void jobFinished(String kind, String outcome, Instant createdAt) {
		Timer timer = jobs.get(kind + "/" + outcome);
		if (timer != null) {
			Duration took = Duration.between(createdAt, clock.instant());
			AfterCommit.run(() -> timer.record(took.isNegative() ? Duration.ZERO : took));
		}
	}

	@Override
	public void refresh() {
		Instant now = clock.instant();
		queued.set(jdbc.sql("SELECT count(*) FROM analysis_job WHERE status = 'QUEUED'").query(Long.class).single());
		stuck.set(jdbc.sql("SELECT count(*) FROM analysis_job WHERE status = 'QUEUED' AND last_requested_at < ?")
			.param(now.minus(properties.watchdogTimeout()).atOffset(ZoneOffset.UTC))
			.query(Long.class)
			.single());
		refreshQueueDepth(properties.requestQueue(), requestQueueDepth);
		deadLetters.forEach(this::refreshQueueDepth);
	}

	private void refreshQueueDepth(String queue, AtomicLong depth) {
		try {
			String url = sqs.getQueueUrl(r -> r.queueName(queue)).get(5, TimeUnit.SECONDS).queueUrl();
			String messages = sqs.getQueueAttributes(r -> r.queueUrl(url)
				.attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
				.get(5, TimeUnit.SECONDS)
				.attributes()
				.get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES);
			depth.set(Long.parseLong(messages));
		}
		catch (Exception e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			log.warn("Couldn't read the depth of {}; keeping the last value", queue, e);
		}
	}
}
