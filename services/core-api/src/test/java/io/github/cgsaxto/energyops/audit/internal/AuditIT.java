package io.github.cgsaxto.energyops.audit.internal;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.staff.StaffRolesRevoked;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The configuration audit (AUD-01) through real API calls. */
class AuditIT extends IntegrationTestSupport {

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void buildingChangesAreAuditedWithTheirActorAndOnlyRealChangesCount() throws Exception {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"AUA-01","name":"Audit test","latitude":53.3,"longitude":-6.2,"stationId":"dublin-airport"}
				""");
		postJson("/api/v1/buildings/AUA-01/meters", manager, "{\"mprn\":\"10000001040\"}");
		assertThat(call("PUT", "/api/v1/buildings/AUA-01/assignments/fm.dublin", manager)).isEqualTo(204);
		assertThat(call("PUT", "/api/v1/buildings/AUA-01/assignments/fm.dublin", manager)).isEqualTo(204); // no change
		assertThat(call("DELETE", "/api/v1/buildings/AUA-01/assignments/fm.dublin", manager)).isEqualTo(204);
		assertThat(call("DELETE", "/api/v1/buildings/AUA-01/assignments/fm.dublin", manager)).isEqualTo(204); // no change

		await(() -> entries("AUA-01").stream().anyMatch(e -> e.get("action").asString()
			.equals("FACILITY_MANAGER_UNASSIGNED")));
		Thread.sleep(1000); // anything the repeated calls might have added would be in by now
		List<JsonNode> entries = entries("AUA-01");
		assertThat(entries).extracting(e -> e.get("action").asString()).containsExactly("FACILITY_MANAGER_UNASSIGNED",
				"FACILITY_MANAGER_ASSIGNED", "METER_ADDED", "BUILDING_CREATED");
		assertThat(entries).allSatisfy(e -> assertThat(e.get("actor").asString()).isEqualTo("energy.manager"));
		assertThat(entries.get(1).get("details").get("username").asString()).isEqualTo("fm.dublin");
		assertThat(entries.get(2).get("details").get("mprn").asString()).isEqualTo("10000001040");
	}

	@Test
	void assignmentsRemovedAfterARevokedRoleAreAuditedAsTheSystem() throws Exception {
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, roles) VALUES ('it-audit-fm', 'it.audit.fm', '{FACILITY_MANAGER}')
				ON CONFLICT DO NOTHING
				""").update();
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"AUB-01","name":"Audit test","latitude":53.3,"longitude":-6.2,"stationId":"dublin-airport"}
				""");
		assertThat(call("PUT", "/api/v1/buildings/AUB-01/assignments/it.audit.fm", manager)).isEqualTo(204);
		jdbc.sql("UPDATE staff_member SET roles = '{VIEWER}' WHERE subject = 'it-audit-fm'").update();

		tx.executeWithoutResult(s -> publisher.publishEvent(
				new StaffRolesRevoked("it-audit-fm", "it.audit.fm", Set.of("FACILITY_MANAGER"))));

		await(() -> entries("AUB-01").stream().anyMatch(e -> e.get("action").asString()
			.equals("ASSIGNMENTS_REMOVED_ROLE_REVOKED")));
		JsonNode removal = entries("AUB-01").getFirst();
		assertThat(removal.get("actor").isNull()).isTrue();
		assertThat(removal.get("details").get("username").asString()).isEqualTo("it.audit.fm");
	}

	@Test
	void theAuditIsAppendOnlyAndForEnergyManagers() {
		assertThatThrownBy(() -> jdbc.sql("UPDATE audit_entry SET action = 'X'").update())
			.rootCause().hasMessageContaining("permission denied for table audit_entry");
		assertThatThrownBy(() -> jdbc.sql("DELETE FROM audit_entry").update())
			.rootCause().hasMessageContaining("permission denied for table audit_entry");
		assertThat(get("/api/v1/audit", userToken("fm.cork")).statusCode()).isEqualTo(403);
		assertThat(get("/api/v1/audit", userToken("viewer")).statusCode()).isEqualTo(403);
		assertThat(get("/api/v1/audit?limit=0", userToken("energy.manager")).statusCode()).isEqualTo(400);
	}

	@Test
	void pagesGoBackInTime() throws Exception {
		String manager = userToken("energy.manager");
		for (String code : List.of("AUC-01", "AUD-01", "AUE-01")) {
			postJson("/api/v1/buildings", manager, """
					{"code":"%s","name":"Audit test","latitude":53.3,"longitude":-6.2,"stationId":"dublin-airport"}
					""".formatted(code));
		}
		await(() -> !entries("AUE-01").isEmpty());

		JsonNode first = JSON.readTree(get("/api/v1/audit?limit=2", manager).body());
		JsonNode second = JSON.readTree(get("/api/v1/audit?limit=2&before=" + first.get("nextBefore").asLong(), manager)
			.body());

		long lastOfFirst = first.get("items").get(1).get("seq").asLong();
		assertThat(second.get("items").get(0).get("seq").asLong()).isLessThan(lastOfFirst);
	}

	private List<JsonNode> entries(String building) {
		HttpResponse<String> response = get("/api/v1/audit?building=" + building, userToken("energy.manager"));
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return JSON.readTree(response.body()).get("items").valueStream().toList();
	}

	private int call(String method, String path, String token) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).method(method, HttpRequest.BodyPublishers.noBody()).build())
			.statusCode();
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out");
			}
			Thread.sleep(100);
		}
	}
}
