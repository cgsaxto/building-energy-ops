package io.github.cgsaxto.energyops.staff.internal;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ordering and revocation in the staff directory (ADR-0022). Refreshes are driven directly with chosen token ids
 * and issue times; BuildingAccessIT covers provisioning through real requests, StaffRevocationListenerIT the
 * listener's own guard.
 */
class StaffDirectoryIT extends IntegrationTestSupport {

	static final Instant T0 = Instant.parse("2026-11-14T09:00:00Z");

	@Autowired
	StaffService staff;

	@Autowired
	JdbcClient jdbc;

	@Test
	void aNewerTokenThenAnOlderOneKeepsTheNewerEmail() {
		StaffMember newer = member("it-order-1", "it.order1", "new@brightwater.example", "FACILITY_MANAGER");
		StaffMember older = member("it-order-1", "it.order1", "old@brightwater.example", "FACILITY_MANAGER");

		assertThat(staff.provision(newer, "jti-new", T0.plusSeconds(60), T0.plusSeconds(61))).isTrue();
		// The older token's request arrives last (e.g. a slow request from before the address changed).
		assertThat(staff.provision(older, "jti-old", T0, T0.plusSeconds(62))).isFalse();

		assertThat(staff.bySubject("it-order-1").orElseThrow().email()).isEqualTo("new@brightwater.example");
		assertThat(issuedAt("it-order-1")).isEqualTo(T0.plusSeconds(60));
	}

	@Test
	void concurrentFirstRefreshesKeepTheNewerEmail() throws Exception {
		// No row yet, so there's nothing to lock: both requests insert, and the upsert's WHERE clause decides.
		for (int i = 0; i < 40; i++) {
			int n = i;
			String subject = "it-race-" + n;
			StaffMember newer = member(subject, "it.race" + n, "new@brightwater.example", "VIEWER");
			StaffMember older = member(subject, "it.race" + n, "old@brightwater.example", "VIEWER");
			CyclicBarrier start = new CyclicBarrier(2);
			try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
				Future<?> a = pool.submit(() -> {
					start.await();
					return staff.provision(newer, "n" + n, T0.plusSeconds(60), T0);
				});
				Future<?> b = pool.submit(() -> {
					start.await();
					return staff.provision(older, "o" + n, T0, T0);
				});
				a.get();
				b.get();
			}
			assertThat(staff.bySubject(subject).orElseThrow().email()).as(subject).isEqualTo("new@brightwater.example");
		}
	}

	@Test
	void anOlderTokenThenANewerOneAppliesTheNewer() {
		staff.provision(member("it-order-2", "it.order2", "old@brightwater.example", "VIEWER"), "a", T0, T0);
		staff.provision(member("it-order-2", "it.order2", "new@brightwater.example", "VIEWER"), "b",
				T0.plusSeconds(60), T0.plusSeconds(61));

		assertThat(staff.bySubject("it-order-2").orElseThrow().email()).isEqualTo("new@brightwater.example");
	}

	@Test
	void aSeededRowIsRefreshedByAnyToken() {
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, display_name, email, roles)
				VALUES ('it-seeded', 'it.seeded', 'Seeded', 'seed@brightwater.example', '{VIEWER}')
				""").update();

		assertThat(staff.provision(member("it-seeded", "it.seeded", "real@brightwater.example", "VIEWER"), "c",
				Instant.EPOCH, T0)).isTrue();
		assertThat(staff.bySubject("it-seeded").orElseThrow().email()).isEqualTo("real@brightwater.example");
	}

	@Test
	void aRevokedFacilityManagerLosesAssignmentsAndCantBeAssignedEvenByAStaleToken() throws Exception {
		String manager = userToken("energy.manager");
		staff.provision(member("it-revoke", "it.revoke", "fm@brightwater.example", "FACILITY_MANAGER"), "r1", T0, T0);
		assertThat(put("/api/v1/buildings/GWY-01/assignments/it.revoke", manager)).isEqualTo(204);
		assertThat(assignments("it-revoke")).isOne();

		// The identity provider revoked the role; the user's next token no longer carries it.
		staff.provision(member("it-revoke", "it.revoke", "fm@brightwater.example", "VIEWER"), "r2",
				T0.plusSeconds(600), T0.plusSeconds(601));

		await(() -> assignments("it-revoke") == 0);
		assertThat(put("/api/v1/buildings/GWY-01/assignments/it.revoke", manager)).isEqualTo(400);

		// A request still carrying the old token (issued before the revocation) must not restore the role.
		assertThat(staff.provision(member("it-revoke", "it.revoke", "fm@brightwater.example", "FACILITY_MANAGER"),
				"r1-replayed", T0.plusSeconds(1), T0.plusSeconds(602))).isFalse();
		assertThat(staff.bySubject("it-revoke").orElseThrow().roles()).containsExactly("VIEWER");
		assertThat(put("/api/v1/buildings/GWY-01/assignments/it.revoke", manager)).isEqualTo(400);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private static StaffMember member(String subject, String username, String email, String role) {
		return new StaffMember(subject, username, username, email, Set.of(role));
	}

	private Instant issuedAt(String subject) {
		return jdbc.sql("SELECT token_issued_at FROM staff_member WHERE subject = ?").param(subject)
			.query(java.time.OffsetDateTime.class).single().toInstant();
	}

	private long assignments(String subject) {
		return jdbc.sql("SELECT count(*) FROM building_assignment WHERE subject = ?").param(subject)
			.query(Long.class).single();
	}

	private int put(String path, String token) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).PUT(HttpRequest.BodyPublishers.noBody()).build()).statusCode();
	}

	private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out");
			}
			Thread.sleep(100);
		}
	}
}
