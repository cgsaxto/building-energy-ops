package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.ConsumptionQuery;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Expected;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Point;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Loads readings and stored expectations, and shapes them with {@link ConsumptionSeries}. */
@Service
class ConsumptionService implements ConsumptionQuery {

	private final BuildingDirectory buildings;

	private final MeterDataQuery data;

	private final JdbcClient jdbc;

	private final WorkingCalendar calendar;

	ConsumptionService(BuildingDirectory buildings, MeterDataQuery data, JdbcClient jdbc, WorkingCalendar calendar) {
		this.buildings = buildings;
		this.data = data;
		this.jdbc = jdbc;
		this.calendar = calendar;
	}

	@Override
	public Optional<LocalDate> lastDayWithReadings(UUID buildingId) {
		return buildings.building(buildingId).flatMap(b -> data.lastReadingDay(b.meterIds()));
	}

	@Override
	public List<DailyConsumption> daily(UUID buildingId, LocalDate from, LocalDate to) {
		BuildingInfo building = buildings.building(buildingId)
			.orElseThrow(() -> new NotFoundException("No building " + buildingId));
		return ConsumptionSeries.daily(hourly(building, from, to)).stream()
			.map(d -> new DailyConsumption(d.localDate(), d.dayType().name(), d.plannedActivity(), d.actualKwh(),
					d.complete(),
					d.expectedKwh()))
			.toList();
	}

	List<Point> hourly(BuildingInfo building, LocalDate from, LocalDate to) {
		Instant start = DublinTime.startOfDay(from);
		Instant end = DublinTime.startOfDay(to.plusDays(1));
		return ConsumptionSeries.hourly(from, to, building.meterIds().size(),
				building.meterIds().isEmpty() ? Map.of() : data.hourlyConsumption(building.meterIds(), start, end),
				expected(building.id(), start, end), buildings.plannedActivities(building.id(), start, end), calendar.current());
	}

	private Map<Instant, Expected> expected(UUID buildingId, Instant start, Instant end) {
		Map<Instant, Expected> byHour = new HashMap<>();
		jdbc.sql("""
				SELECT hour_start, expected_kwh, lower_kwh, upper_kwh, low_confidence FROM expected_consumption
				WHERE building_id = ? AND hour_start >= ? AND hour_start < ?
				""").params(buildingId, start.atOffset(ZoneOffset.UTC), end.atOffset(ZoneOffset.UTC))
			.query(rs -> {
				byHour.put(rs.getObject("hour_start", OffsetDateTime.class).toInstant(),
						new Expected(rs.getBigDecimal("expected_kwh"), rs.getBigDecimal("lower_kwh"),
								rs.getBigDecimal("upper_kwh"), rs.getBoolean("low_confidence")));
			});
		return byHour;
	}
}
