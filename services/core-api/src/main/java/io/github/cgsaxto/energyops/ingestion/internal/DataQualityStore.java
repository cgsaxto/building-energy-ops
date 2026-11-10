package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.Issue;
import io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.Reading;
import io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.instant;
import static io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.utc;

@Repository
class DataQualityStore {

	private final JdbcClient jdbc;

	private final JsonMapper json;

	DataQualityStore(JdbcClient jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	record Finding(UUID id, String buildingCode, String mprn, String type, LocalDate day, Map<String, Object> detail,
			UUID firstBatchId, OffsetDateTime foundAt) {
	}

	/** Effective readings of the meter for whole local days {@code from..to} (inclusive). */
	List<Reading> effectiveReadings(UUID meterId, LocalDate from, LocalDate to) {
		return jdbc.sql("""
				SELECT interval_start, kwh, quality FROM meter_reading_current
				WHERE meter_id = ? AND interval_start >= ? AND interval_start < ?
				ORDER BY interval_start
				""").params(meterId, utc(DublinTime.startOfDay(from)), utc(DublinTime.startOfDay(to.plusDays(1))))
			.query((rs, n) -> new Reading(instant(rs, "interval_start"), rs.getBigDecimal("kwh"),
					ReadingQuality.valueOf(rs.getString("quality"))))
			.list();
	}

	Optional<LocalDate> firstDay(UUID meterId) {
		return jdbc.sql("SELECT min(interval_start) FROM meter_reading WHERE meter_id = ?").param(meterId)
			.query((rs, n) -> instant(rs, "min")).optional().map(DublinTime::localDate);
	}

	/** Inserts the finding unless one exists for the same meter, type and day; returns its id if new. */
	Optional<UUID> insertIfNew(UUID meterId, Issue issue, UUID batchId) {
		return jdbc.sql("""
				INSERT INTO data_quality_finding (id, meter_id, type, day, detail, first_batch_id)
				VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)
				ON CONFLICT (meter_id, type, day) DO NOTHING
				RETURNING id
				""").params(Uuids.v7(), meterId, issue.type().name(), issue.day(), json.writeValueAsString(issue.detail()),
					batchId)
			.query(UUID.class).optional();
	}

	List<Finding> between(LocalDate from, LocalDate to) {
		return jdbc.sql("""
				SELECT f.id, b.code, m.mprn, f.type, f.day, f.detail, f.first_batch_id, f.found_at
				FROM data_quality_finding f JOIN meter m ON m.id = f.meter_id JOIN building b ON b.id = m.building_id
				WHERE f.day BETWEEN ? AND ? ORDER BY f.day, b.code, m.mprn, f.type
				""").params(from, to)
			.query((rs, n) -> new Finding(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("mprn"),
					rs.getString("type"), rs.getObject("day", LocalDate.class),
					json.readValue(rs.getString("detail"), new TypeReference<Map<String, Object>>() { }),
					rs.getObject("first_batch_id", UUID.class), rs.getObject("found_at", OffsetDateTime.class)))
			.list();
	}
}
