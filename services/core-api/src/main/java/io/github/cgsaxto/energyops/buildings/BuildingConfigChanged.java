package io.github.cgsaxto.energyops.buildings;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A building's configuration changed (recorded by the audit module, AUD-01). Only real changes are announced: an
 * assignment that already existed isn't.
 *
 * @param id     identifies this change
 * @param action BUILDING_CREATED, BUILDING_UPDATED, BUILDING_DELETED, METER_ADDED, METER_UPDATED, METER_REMOVED,
 *               FACILITY_MANAGER_ASSIGNED, FACILITY_MANAGER_UNASSIGNED, ASSIGNMENTS_REMOVED_ROLE_REVOKED,
 *               PLANNED_ACTIVITY_ADDED, PLANNED_ACTIVITY_REMOVED, TARIFF_ADDED or TARIFF_CORRECTED
 * @param actor  the acting user's subject; null for the system
 */
public record BuildingConfigChanged(UUID id, String action, UUID buildingId, String buildingCode, String actor,
		Map<String, String> details, Instant at) {

	public BuildingConfigChanged {
		details = Map.copyOf(details);
	}
}
