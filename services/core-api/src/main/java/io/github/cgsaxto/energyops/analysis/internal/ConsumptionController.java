package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Expected;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Granularity;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Point;
import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/v1/buildings/{code}/consumption}: actual vs expected, for charts (UI-02). Energy managers see
 * every building, facility managers the buildings they are assigned to (ADR-0007), both by hour and by day.
 * Viewers see every building but only daily aggregates, since hourly data shows when a building is empty (threat
 * model T5).
 */
@RestController
class ConsumptionController {

	static final int MAX_HOURLY_DAYS = 31;

	static final int MAX_DAILY_DAYS = 366;

	private static final Set<String> HOURLY_READERS = Set.of("ROLE_ENERGY_MANAGER", "ROLE_FACILITY_MANAGER");

	private final BuildingDirectory buildings;

	private final BuildingAccess access;

	private final MeterDataQuery data;

	private final JdbcClient jdbc;

	private final OrganisationCalendar calendar = OrganisationCalendar.irish(); // as in the extracts (ExtractBuilder)

	ConsumptionController(BuildingDirectory buildings, BuildingAccess access, MeterDataQuery data, JdbcClient jdbc) {
		this.buildings = buildings;
		this.access = access;
		this.data = data;
		this.jdbc = jdbc;
	}

	record Consumption(String building, LocalDate from, LocalDate to, String granularity, String timezone, int meters,
			List<Point> points) {
	}

	@GetMapping("/api/v1/buildings/{code}/consumption")
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER', 'VIEWER')")
	@Operation(summary = "Actual vs expected consumption per hour or local day (from and to inclusive, Europe/Dublin)")
	Consumption consumption(@PathVariable String code,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
			@RequestParam(defaultValue = "day") String granularity, Authentication caller) {
		Granularity g = Granularity.parse(granularity);
		if (g == Granularity.HOUR && caller.getAuthorities().stream()
			.noneMatch(a -> HOURLY_READERS.contains(a.getAuthority()))) {
			throw new AccessDeniedException("Hourly consumption is restricted to energy and facility managers");
		}
		long days = ChronoUnit.DAYS.between(from, to) + 1;
		int max = g == Granularity.HOUR ? MAX_HOURLY_DAYS : MAX_DAILY_DAYS;
		if (days < 1 || days > max) {
			throw new IllegalArgumentException("from..to must span 1 to " + max + " days for granularity "
					+ g.name().toLowerCase(Locale.ROOT));
		}
		BuildingInfo building = buildings.building(code, access.scopeOf(caller))
			.orElseThrow(() -> new NotFoundException("No building with code " + code));

		Instant start = DublinTime.startOfDay(from);
		Instant end = DublinTime.startOfDay(to.plusDays(1));
		List<Point> hours = ConsumptionSeries.hourly(from, to, building.meterIds().size(),
				building.meterIds().isEmpty() ? Map.of() : data.hourlyConsumption(building.meterIds(), start, end),
				expected(building, start, end), calendar);
		return new Consumption(building.code(), from, to, g.name().toLowerCase(Locale.ROOT),
				DublinTime.ZONE.getId(), building.meterIds().size(),
				g == Granularity.HOUR ? hours : ConsumptionSeries.daily(hours));
	}

	private Map<Instant, Expected> expected(BuildingInfo building, Instant start, Instant end) {
		Map<Instant, Expected> byHour = new HashMap<>();
		jdbc.sql("""
				SELECT hour_start, expected_kwh, lower_kwh, upper_kwh, low_confidence FROM expected_consumption
				WHERE building_id = ? AND hour_start >= ? AND hour_start < ?
				""").params(building.id(), start.atOffset(ZoneOffset.UTC), end.atOffset(ZoneOffset.UTC))
			.query(rs -> {
				byHour.put(rs.getObject("hour_start", OffsetDateTime.class).toInstant(),
						new Expected(rs.getBigDecimal("expected_kwh"), rs.getBigDecimal("lower_kwh"),
								rs.getBigDecimal("upper_kwh"), rs.getBoolean("low_confidence")));
			});
		return byHour;
	}
}
