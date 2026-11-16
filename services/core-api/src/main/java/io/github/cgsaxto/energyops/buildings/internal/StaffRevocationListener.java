package io.github.cgsaxto.energyops.buildings.internal;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.buildings.BuildingConfigChanged;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffRolesRevoked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Someone who is no longer a facility manager keeps no building assignments (ADR-0022), so they lose access and
 * aren't picked for new cases. Runs after the staff refresh commits; skipped if the role was granted back in the
 * meantime (the directory is checked, not the event).
 */
@Component
class StaffRevocationListener {

	private static final Logger log = LoggerFactory.getLogger(StaffRevocationListener.class);

	private final StaffDirectory staff;

	private final JdbcClient jdbc;

	private final ApplicationEventPublisher events;

	private final Clock clock;

	StaffRevocationListener(StaffDirectory staff, JdbcClient jdbc, ApplicationEventPublisher events,
			Optional<Clock> clock) {
		this.staff = staff;
		this.jdbc = jdbc;
		this.events = events;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@ApplicationModuleListener
	void on(StaffRolesRevoked event) {
		if (!event.roles().contains(BuildingService.FACILITY_MANAGER) || staff.bySubject(event.subject())
			.map(m -> m.hasRole(BuildingService.FACILITY_MANAGER)).orElse(false)) {
			return;
		}
		List<Map<String, Object>> removed = jdbc.sql("""
				DELETE FROM building_assignment a USING building b WHERE a.building_id = b.id AND a.subject = ?
				RETURNING b.id, b.code
				""").param(event.subject()).query().listOfRows();
		for (Map<String, Object> building : removed) {
			events.publishEvent(new BuildingConfigChanged(Uuids.v7(), "ASSIGNMENTS_REMOVED_ROLE_REVOKED",
					(UUID) building.get("id"), (String) building.get("code"), null,
					Map.of("username", event.username()), clock.instant()));
		}
		if (!removed.isEmpty()) {
			log.info("Removed {} building assignment(s) of {}: no longer a facility manager", removed.size(),
					event.username());
		}
	}
}
