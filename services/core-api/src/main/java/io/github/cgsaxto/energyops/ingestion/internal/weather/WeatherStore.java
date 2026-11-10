package io.github.cgsaxto.energyops.ingestion.internal.weather;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class WeatherStore {

	private final JdbcClient jdbc;

	private final JdbcTemplate template;

	WeatherStore(JdbcClient jdbc, JdbcTemplate template) {
		this.jdbc = jdbc;
		this.template = template;
	}

	record Row(Instant observedAt, BigDecimal airTempC) {
	}

	record Provenance(String source, String product, String model, String dataVersion, Instant retrievedAt) {
	}

	/** Effective temperature per hour for the station between the two instants (inclusive). */
	Map<Instant, BigDecimal> effective(String stationId, Instant from, Instant to) {
		Map<Instant, BigDecimal> result = new HashMap<>();
		jdbc.sql("""
				SELECT observed_at, air_temp_c FROM weather_observation_current
				WHERE station_id = ? AND observed_at BETWEEN ? AND ?
				""").params(stationId, utc(from), utc(to))
			.query((rs, n) -> Map.entry(rs.getObject("observed_at", OffsetDateTime.class).toInstant(),
					rs.getBigDecimal("air_temp_c")))
			.list().forEach(e -> result.put(e.getKey(), e.getValue()));
		return result;
	}

	/** Inserts or updates one source's values; unchanged rows are left alone. */
	void upsert(String stationId, List<Row> rows, Provenance p) {
		template.batchUpdate("""
				INSERT INTO weather_observation (station_id, observed_at, source, air_temp_c, product, model, data_version, retrieved_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (station_id, observed_at, source) DO UPDATE
				SET air_temp_c = EXCLUDED.air_temp_c, product = EXCLUDED.product, model = EXCLUDED.model,
				    data_version = EXCLUDED.data_version, retrieved_at = EXCLUDED.retrieved_at
				WHERE weather_observation.air_temp_c IS DISTINCT FROM EXCLUDED.air_temp_c
				   OR weather_observation.model IS DISTINCT FROM EXCLUDED.model
				""", rows.stream().map(r -> new Object[] { stationId, utc(r.observedAt()), p.source(), r.airTempC(),
						p.product(), p.model(), p.dataVersion(), utc(p.retrievedAt()) }).toList());
	}

	/** The data_version of the most recent Met Éireann import for the station, if any. */
	Optional<String> latestMetEireannVersion(String stationId) {
		return jdbc.sql("""
				SELECT data_version FROM weather_observation
				WHERE station_id = ? AND source = 'MET_EIREANN' ORDER BY retrieved_at DESC, observed_at DESC LIMIT 1
				""").param(stationId).query(String.class).optional();
	}

	Optional<Instant> latestObservation(String stationId, String source) {
		return jdbc.sql("SELECT max(observed_at) FROM weather_observation WHERE station_id = ? AND source = ?")
			.params(stationId, source)
			.query((rs, n) -> Optional.ofNullable(rs.getObject(1, OffsetDateTime.class)).map(OffsetDateTime::toInstant))
			.single();
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}
}
