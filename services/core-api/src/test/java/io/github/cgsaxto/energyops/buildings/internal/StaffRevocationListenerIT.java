package io.github.cgsaxto.energyops.buildings.internal;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffRolesRevoked;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/** The listener acts on the directory's current roles, not the event's: a role granted back in time keeps access. */
class StaffRevocationListenerIT extends IntegrationTestSupport {

	static final String GWY = "0192a000-0000-7000-8000-000000000003";

	@Autowired
	StaffDirectory staff;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ApplicationEventPublisher events;

	/** Not the bean: its proxy runs the listener asynchronously, so assertions could pass before it ran. */
	StaffRevocationListener listener;

	@BeforeEach
	void memberWithAnAssignment() {
		listener = new StaffRevocationListener(staff, jdbc, events, java.util.Optional.empty());
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, roles) VALUES ('it-listener', 'it.listener', '{FACILITY_MANAGER}')
				ON CONFLICT (subject) DO UPDATE SET roles = '{FACILITY_MANAGER}'
				""").update();
		jdbc.sql("INSERT INTO building_assignment (building_id, subject) VALUES (?::uuid, 'it-listener') "
				+ "ON CONFLICT DO NOTHING").param(GWY).update();
	}

	@Test
	void roleGrantedBackBeforeTheEventIsHandledKeepsTheAssignment() {
		listener.on(new StaffRolesRevoked("it-listener", "it.listener", Set.of("FACILITY_MANAGER")));

		assertThat(assignments()).isOne();
	}

	@Test
	void roleStillRevokedWhenTheEventIsHandledRemovesTheAssignment() {
		jdbc.sql("UPDATE staff_member SET roles = '{VIEWER}' WHERE subject = 'it-listener'").update();

		listener.on(new StaffRolesRevoked("it-listener", "it.listener", Set.of("FACILITY_MANAGER")));

		assertThat(assignments()).isZero();
	}

	@Test
	void revokingAnotherRoleLeavesAssignmentsAlone() {
		jdbc.sql("UPDATE staff_member SET roles = '{VIEWER}' WHERE subject = 'it-listener'").update();

		listener.on(new StaffRolesRevoked("it-listener", "it.listener", Set.of("ENERGY_MANAGER")));

		assertThat(assignments()).isOne();
	}

	private long assignments() {
		return jdbc.sql("SELECT count(*) FROM building_assignment WHERE subject = 'it-listener'").query(Long.class)
			.single();
	}
}
