package io.github.cgsaxto.energyops.analysis.internal;

import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Granularity;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Point;
import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.format.annotation.DateTimeFormat;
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
 * model T5). Without {@code to}, the period ends on the building's last day with readings (the demo's data is
 * months old); without {@code from}, it covers the {@value #DEFAULT_HOURLY_DAYS} or {@value #DEFAULT_DAILY_DAYS}
 * days up to {@code to}, so the console opens on the latest data.
 */
@RestController
class ConsumptionController {

	static final int MAX_HOURLY_DAYS = 31;

	static final int MAX_DAILY_DAYS = 366;

	static final int DEFAULT_HOURLY_DAYS = 14;

	static final int DEFAULT_DAILY_DAYS = 90;

	private static final Set<String> HOURLY_READERS = Set.of("ROLE_ENERGY_MANAGER", "ROLE_FACILITY_MANAGER");

	private final BuildingDirectory buildings;

	private final BuildingAccess access;

	private final ConsumptionService consumption;

	private final Clock clock;

	ConsumptionController(BuildingDirectory buildings, BuildingAccess access, ConsumptionService consumption,
			Optional<Clock> clock) {
		this.buildings = buildings;
		this.access = access;
		this.consumption = consumption;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	record Consumption(String building, LocalDate from, LocalDate to, String granularity, String timezone, int meters,
			List<Point> points) {
	}

	@GetMapping("/api/v1/buildings/{code}/consumption")
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER', 'VIEWER')")
	@Operation(summary = "Actual vs expected consumption per hour or local day (from and to inclusive, Europe/Dublin; "
			+ "by default the latest 14 days by hour or 90 by day, up to the last day with readings)")
	Consumption consumption(@PathVariable String code,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
			@RequestParam(defaultValue = "day") String granularity, Authentication caller) {
		Granularity g = Granularity.parse(granularity);
		if (g == Granularity.HOUR && caller.getAuthorities().stream()
			.noneMatch(a -> HOURLY_READERS.contains(a.getAuthority()))) {
			throw new AccessDeniedException("Hourly consumption is restricted to energy and facility managers");
		}
		BuildingInfo building = buildings.building(code, access.scopeOf(caller))
			.orElseThrow(() -> new NotFoundException("No building with code " + code));
		if (to == null) {
			to = consumption.lastDayWithReadings(building.id())
				.orElse(DublinTime.localDate(clock.instant()).minusDays(1));
		}
		if (from == null) {
			from = to.minusDays((g == Granularity.HOUR ? DEFAULT_HOURLY_DAYS : DEFAULT_DAILY_DAYS) - 1);
		}
		long days = ChronoUnit.DAYS.between(from, to) + 1;
		int max = g == Granularity.HOUR ? MAX_HOURLY_DAYS : MAX_DAILY_DAYS;
		if (days < 1 || days > max) {
			throw new IllegalArgumentException("from..to must span 1 to " + max + " days for granularity "
					+ g.name().toLowerCase(Locale.ROOT));
		}

		List<Point> hours = consumption.hourly(building, from, to);
		return new Consumption(building.code(), from, to, g.name().toLowerCase(Locale.ROOT),
				DublinTime.ZONE.getId(), building.meterIds().size(),
				g == Granularity.HOUR ? hours : ConsumptionSeries.daily(hours));
	}
}
