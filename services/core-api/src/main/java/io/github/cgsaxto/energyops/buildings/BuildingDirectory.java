package io.github.cgsaxto.energyops.buildings;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Published API of the buildings module: what analysis needs to know about a building. */
public interface BuildingDirectory {

	/** For system processes (imports, analysis) acting on no one's behalf: not scoped. */
	Optional<BuildingInfo> building(UUID buildingId);

	/**
	 * For requests: empty if there is no such building.
	 *
	 * @throws org.springframework.security.access.AccessDeniedException if it is outside the caller's scope
	 */
	Optional<BuildingInfo> building(String code, BuildingScope scope);

	/** The buildings in the scope, by code, with their names and meters (the console's overview, UI-01). */
	List<BuildingSummary> visible(BuildingScope scope);

	record BuildingSummary(UUID id, String code, String name, List<UUID> meterIds) {

		public BuildingSummary {
			meterIds = List.copyOf(meterIds);
		}
	}

	/** The tariff valid on the day (BLD-03), if one is configured. */
	Optional<Tariff> tariffOn(UUID buildingId, LocalDate day);

	/**
	 * Subjects of the building's facility managers who still hold the role in the staff directory (ADR-0022), so
	 * a revoked one isn't picked even before their assignment is removed.
	 */
	List<String> facilityManagers(UUID buildingId);

	record Tariff(BigDecimal dayRateEurPerKwh, BigDecimal nightRateEurPerKwh, BigDecimal emissionFactorKgPerKwh) {
	}

	/** BLD-06: planned activities overlapping {@code [from, to)}. Not scoped: for system processes. */
	List<PlannedActivity> plannedActivities(UUID buildingId, Instant from, Instant to);

	record PlannedActivity(UUID id, Instant startsAt, Instant endsAt, String note) {

		public boolean covers(Instant hourStart) {
			return hourStart.isBefore(endsAt) && hourStart.plusSeconds(3600).isAfter(startsAt);
		}
	}

	/**
	 * @param openingTime start of operating hours on working days (Europe/Dublin)
	 * @param closingTime end of operating hours (exclusive)
	 */
	record BuildingInfo(UUID id, String code, String stationId, LocalTime openingTime, LocalTime closingTime,
			List<UUID> meterIds) {

		public BuildingInfo {
			meterIds = List.copyOf(meterIds);
		}
	}
}
