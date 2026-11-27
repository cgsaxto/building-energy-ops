package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.ingestion.MeterDataQuery;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class MeterDataQueryService implements MeterDataQuery {

	private final JdbcClient jdbc;

	private final JsonMapper json;

	MeterDataQueryService(JdbcClient jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	@Override
	public Map<Instant, HourlyConsumption> hourlyConsumption(Collection<UUID> meterIds, Instant from, Instant to) {
		Map<Instant, HourlyConsumption> result = new HashMap<>();
		if (meterIds.isEmpty()) {
			return result;
		}
		// date_trunc with an explicit zone: independent of the session time zone of the connection.
		jdbc.sql("""
				SELECT date_trunc('hour', interval_start, 'UTC') AS hour, sum(kwh) AS kwh, count(*) AS present,
				       count(*) FILTER (WHERE quality = 'ESTIMATED') AS estimated
				FROM meter_reading_current
				WHERE meter_id = ANY(?) AND interval_start >= ? AND interval_start < ?
				GROUP BY 1
				""").params(meterIds.toArray(UUID[]::new), utc(from), utc(to))
			.query((rs, n) -> Map.entry(rs.getObject("hour", OffsetDateTime.class).toInstant(),
					new HourlyConsumption(rs.getBigDecimal("kwh"), rs.getInt("present"), rs.getInt("estimated"))))
			.list().forEach(e -> result.put(e.getKey(), e.getValue()));
		return result;
	}

	@Override
	public Optional<LocalDate> lastReadingDay(Collection<UUID> meterIds) {
		if (meterIds.isEmpty()) {
			return Optional.empty();
		}
		return jdbc.sql("SELECT max(interval_start) FROM meter_reading_current WHERE meter_id = ANY(?)")
			.param(meterIds.toArray(UUID[]::new)).query(OffsetDateTime.class).optional()
			.map(t -> DublinTime.localDate(t.toInstant()));
	}

	@Override
	public Map<Instant, HourlyTemperature> hourlyTemperature(String stationId, Instant from, Instant to) {
		Map<Instant, HourlyTemperature> result = new HashMap<>();
		jdbc.sql("""
				SELECT observed_at, air_temp_c, source FROM weather_observation_current
				WHERE station_id = ? AND observed_at >= ? AND observed_at < ?
				""").params(stationId, utc(from), utc(to))
			.query((rs, n) -> Map.entry(rs.getObject("observed_at", OffsetDateTime.class).toInstant(),
					new HourlyTemperature(rs.getBigDecimal("air_temp_c"), rs.getString("source"))))
			.list().forEach(e -> result.put(e.getKey(), e.getValue()));
		return result;
	}

	/** Flatline findings store their window as {@code detail.from/to}; every hour it touches is flagged. */
	@Override
	public Set<Instant> flaggedHours(Collection<UUID> meterIds, Instant from, Instant to) {
		Set<Instant> hours = new HashSet<>();
		if (meterIds.isEmpty()) {
			return hours;
		}
		jdbc.sql("""
				SELECT detail FROM data_quality_finding
				WHERE meter_id = ANY(?) AND type = 'FLATLINE' AND day BETWEEN ? AND ?
				""").params(meterIds.toArray(UUID[]::new), from.atOffset(ZoneOffset.UTC).toLocalDate().minusDays(1),
					to.atOffset(ZoneOffset.UTC).toLocalDate().plusDays(1))
			.query((rs, n) -> json.readTree(rs.getString("detail")))
			.list()
			.forEach(detail -> addHours(detail, from, to, hours));
		return hours;
	}

	@Override
	public Set<LocalDate> findingDays(UUID meterId, LocalDate from, LocalDate to) {
		return new HashSet<>(jdbc.sql("""
				SELECT DISTINCT day FROM data_quality_finding WHERE meter_id = ? AND day BETWEEN ? AND ?
				""").params(meterId, from, to).query(LocalDate.class).list());
	}

	private static void addHours(JsonNode detail, Instant from, Instant to, Set<Instant> hours) {
		Instant start = Instant.parse(detail.get("from").asString());
		Instant end = Instant.parse(detail.get("to").asString());
		for (Instant hour = start.truncatedTo(java.time.temporal.ChronoUnit.HOURS); hour.isBefore(end);
				hour = hour.plus(Duration.ofHours(1))) {
			if (!hour.isBefore(from) && hour.isBefore(to)) {
				hours.add(hour);
			}
		}
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}
}
