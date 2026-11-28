package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

import io.github.cgsaxto.energyops.platform.AfterCommit;
import io.github.cgsaxto.energyops.platform.MetricsRefresher;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Import metrics (NFR-05): how stale each building's data is, and how long batches take from upload to finished.
 */
@Component
class IngestionMetrics implements MetricsRefresher {

	static final List<String> OUTCOMES = List.of("COMPLETED", "COMPLETED_WITH_REJECTIONS", "FAILED", "DUPLICATE");

	private final JdbcClient jdbc;

	private final Clock clock;

	private final MultiGauge lag;

	private final Map<String, Timer> batches = new LinkedHashMap<>();

	IngestionMetrics(MeterRegistry registry, JdbcClient jdbc, Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.clock = clock.orElse(Clock.systemUTC());
		this.lag = MultiGauge.builder("energyops.import.lag")
			.description("Seconds since the end of the newest reading of the building's stalest meter")
			.baseUnit("seconds")
			.register(registry);
		for (String outcome : OUTCOMES) {
			batches.put(outcome, Timer.builder("energyops.import.batch.duration")
				.description("An import batch from upload to finished")
				.tag("outcome", outcome)
				.register(registry));
		}
	}

	/** A batch finished; counted once its transaction commits. */
	void batchFinished(String outcome, Instant receivedAt) {
		Timer timer = batches.get(outcome);
		if (timer != null) {
			Duration took = Duration.between(receivedAt, clock.instant());
			AfterCommit.run(() -> timer.record(took.isNegative() ? Duration.ZERO : took));
		}
	}

	/** Buildings whose meters have no readings yet have no lag to report. */
	@Override
	public void refresh() {
		Instant now = clock.instant();
		List<MultiGauge.Row<?>> rows = jdbc.sql("""
				SELECT b.code, min(r.last_end) AS stalest
				FROM building b
				JOIN meter m ON m.building_id = b.id
				LEFT JOIN LATERAL (
				    SELECT max(interval_start) + interval '30 minutes' AS last_end FROM meter_reading WHERE meter_id = m.id
				) r ON true
				GROUP BY b.code
				HAVING min(r.last_end) IS NOT NULL
				""")
			.query((rs, n) -> MultiGauge.Row.of(Tags.of("building", rs.getString("code")),
					Duration.between(rs.getObject("stalest", OffsetDateTime.class).toInstant(), now).toSeconds()))
			.list()
			.stream()
			.<MultiGauge.Row<?>>map(r -> r)
			.toList();
		lag.register(rows, true);
	}
}
