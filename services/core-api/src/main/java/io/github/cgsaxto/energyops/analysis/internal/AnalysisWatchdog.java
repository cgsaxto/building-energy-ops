package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.analysis.AnalysisRequested;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-0005 safety net: a QUEUED job whose result hasn't been applied within the timeout is requested again
 * (same job_id, so a late result still applies once); after the maximum attempts it is FAILED. Covers lost
 * requests, poison messages parked in the DLQ and crashed workers.
 */
@Component
class AnalysisWatchdog {

	private static final Logger log = LoggerFactory.getLogger(AnalysisWatchdog.class);

	private final JdbcClient jdbc;

	private final ApplicationEventPublisher events;

	private final PipelineProperties properties;

	private final AnalysisMetrics metrics;

	AnalysisWatchdog(JdbcClient jdbc, ApplicationEventPublisher events, PipelineProperties properties,
			AnalysisMetrics metrics) {
		this.metrics = metrics;
		this.jdbc = jdbc;
		this.events = events;
		this.properties = properties;
	}

	record Stuck(UUID id, UUID buildingId, int attempts, String manifestKey, String kind) {
	}

	/** @return how many stuck jobs were handled (re-requested or failed) */
	@Transactional
	int check(Instant now) {
		var stuck = jdbc.sql("""
				SELECT id, building_id, attempts, manifest_key, kind FROM analysis_job
				WHERE status = 'QUEUED' AND last_requested_at < ?
				ORDER BY last_requested_at FOR UPDATE SKIP LOCKED
				""").param(now.minus(properties.watchdogTimeout()).atOffset(ZoneOffset.UTC))
			.query((rs, n) -> new Stuck(rs.getObject("id", UUID.class), rs.getObject("building_id", UUID.class),
					rs.getInt("attempts"), rs.getString("manifest_key"), rs.getString("kind")))
			.list();
		for (Stuck job : stuck) {
			if (job.attempts() >= properties.maxAttempts()) {
				String reason = "No result after " + job.attempts() + " requests";
				jdbc.sql("""
						UPDATE analysis_job SET status = 'FAILED', failure_reason = ?, completed_at = ? WHERE id = ?
						RETURNING created_at
						""").params(reason, now.atOffset(ZoneOffset.UTC), job.id())
					.query(java.time.OffsetDateTime.class)
					.optional()
					.ifPresent(created -> metrics.jobFinished(job.kind(), "FAILED", created.toInstant()));
				events.publishEvent(new AnalysisJobFailed(job.id(), job.buildingId(), reason));
				log.warn("Analysis job {} failed: {}", job.id(), reason);
			}
			else {
				jdbc.sql("UPDATE analysis_job SET attempts = attempts + 1, last_requested_at = ? WHERE id = ?")
					.params(now.atOffset(ZoneOffset.UTC), job.id()).update();
				events.publishEvent(new AnalysisRequested(job.id(), job.kind(), job.manifestKey()));
			}
		}
		return stuck.size();
	}

	@Component
	@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
	static class Schedule {

		private final AnalysisWatchdog watchdog;

		// Its own clock: the injected watchdog is a transactional proxy, whose fields are never initialised.
		private final Clock clock;

		Schedule(AnalysisWatchdog watchdog, Optional<Clock> clock) {
			this.watchdog = watchdog;
			this.clock = clock.orElse(Clock.systemUTC());
		}

		@Scheduled(fixedDelayString = "${energyops.analysis.pipeline.watchdog-interval:PT5M}")
		@SchedulerLock(name = "analysis-watchdog", lockAtMostFor = "PT10M")
		void run() {
			watchdog.check(clock.instant());
		}
	}
}
