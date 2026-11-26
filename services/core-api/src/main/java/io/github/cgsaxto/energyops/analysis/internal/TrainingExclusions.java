package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.CandidateLabels;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ANA-05: the days of anomaly candidates are kept out of baseline training, so a fault doesn't become part of the
 * "normal" it is judged against, whether or not its case was confirmed yet. Only a FALSE_POSITIVE label (the
 * consumption was normal after all) returns a candidate's days to training. Planned activities are excluded too,
 * by the extract builder.
 */
@Service
class TrainingExclusions implements CandidateLabels {

	static final Set<String> LABELS = Set.of("FALSE_POSITIVE", "EXPECTED_ACTIVITY", "DATA_ISSUE");

	private final JdbcClient jdbc;

	private final Clock clock;

	TrainingExclusions(JdbcClient jdbc, Optional<Clock> clock) {
		this.jdbc = jdbc;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/**
	 * Local days in {@code [from, to]} covered by a NON_WORKING_DAY_HIGH_USAGE candidate not labelled FALSE_POSITIVE.
	 * Baseload creep candidates span weeks and are never excluded: that would empty the training window.
	 */
	Set<LocalDate> excludedDays(UUID buildingId, LocalDate from, LocalDate to) {
		Set<LocalDate> days = new TreeSet<>();
		jdbc.sql("""
				SELECT first_day, last_day FROM anomaly_candidate
				WHERE building_id = ? AND first_day <= ? AND last_day >= ?
				  AND type = 'NON_WORKING_DAY_HIGH_USAGE' -- creep spans weeks: never excluded (docs/analytics.md §3)
				  AND label IS DISTINCT FROM 'FALSE_POSITIVE'
				""").params(buildingId, to, from)
			.query(rs -> {
				rs.getObject("first_day", LocalDate.class).datesUntil(rs.getObject("last_day", LocalDate.class)
					.plusDays(1)).filter(d -> !d.isBefore(from) && !d.isAfter(to)).forEach(days::add);
			});
		return days;
	}

	@Override
	@Transactional
	public void label(Collection<UUID> candidateIds, String label) {
		if (!LABELS.contains(label)) {
			throw new IllegalArgumentException("Unknown label " + label);
		}
		if (candidateIds.isEmpty()) {
			return;
		}
		jdbc.sql("UPDATE anomaly_candidate SET label = ?, labelled_at = ? WHERE id = ANY (?)")
			.params(label, clock.instant().atOffset(ZoneOffset.UTC), candidateIds.toArray(UUID[]::new)).update();
	}
}
