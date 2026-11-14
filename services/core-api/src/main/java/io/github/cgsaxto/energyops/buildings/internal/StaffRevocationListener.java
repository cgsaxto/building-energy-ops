package io.github.cgsaxto.energyops.buildings.internal;

import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffRolesRevoked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

	StaffRevocationListener(StaffDirectory staff, JdbcClient jdbc) {
		this.staff = staff;
		this.jdbc = jdbc;
	}

	@ApplicationModuleListener
	void on(StaffRolesRevoked event) {
		if (!event.roles().contains(BuildingService.FACILITY_MANAGER) || staff.bySubject(event.subject())
			.map(m -> m.hasRole(BuildingService.FACILITY_MANAGER)).orElse(false)) {
			return;
		}
		int removed = jdbc.sql("DELETE FROM building_assignment WHERE subject = ?").param(event.subject()).update();
		if (removed > 0) {
			log.info("Removed {} building assignment(s) of {}: no longer a facility manager", removed,
					event.username());
		}
	}
}
