package io.github.cgsaxto.energyops.buildings;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Building scoping (ADR-0007): the role × endpoint × building matrix, assignments (BLD-04) and the staff
 * directory they rely on (ADR-0022). Demo assignments: fm.dublin → DUB-01, fm.cork → CRK-01, fm.galway → GWY-01.
 */
class BuildingAccessIT extends IntegrationTestSupport {

	static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

	@Autowired
	JdbcClient jdbc;

	@ParameterizedTest(name = "{0} {1} {2} -> {3}")
	@CsvSource(textBlock = """
			# caller,        endpoint,                  building, status
			energy.manager,  building,                  CRK-01,   200
			energy.manager,  consumption-day,           CRK-01,   200
			energy.manager,  consumption-hour,          CRK-01,   200
			fm.cork,         building,                  CRK-01,   200
			fm.cork,         consumption-day,           CRK-01,   200
			fm.cork,         consumption-hour,          CRK-01,   200
			fm.cork,         building,                  DUB-01,   403
			fm.cork,         consumption-day,           DUB-01,   403
			fm.cork,         consumption-hour,          DUB-01,   403
			fm.dublin,       building,                  DUB-01,   200
			fm.dublin,       consumption-hour,          DUB-01,   200
			fm.dublin,       building,                  CRK-01,   403
			fm.dublin,       consumption-hour,          CRK-01,   403
			viewer,          building,                  CRK-01,   200
			viewer,          consumption-day,           CRK-01,   200
			viewer,          consumption-hour,          CRK-01,   403
			ingestion,       building,                  CRK-01,   403
			ingestion,       consumption-day,           CRK-01,   403
			energy.manager,  assign,                    CRK-01,   204
			fm.cork,         assign,                    CRK-01,   403
			viewer,          assign,                    CRK-01,   403
			energy.manager,  staff,                     -,        200
			fm.cork,         staff,                     -,        403
			""")
	void roleEndpointBuildingMatrix(String caller, String endpoint, String building, int status) {
		String token = token(caller);
		int actual = switch (endpoint) {
			case "building" -> get("/api/v1/buildings/" + building, token).statusCode();
			case "consumption-day" -> get(consumption(building, "day"), token).statusCode();
			case "consumption-hour" -> get(consumption(building, "hour"), token).statusCode();
			case "assign" -> put("/api/v1/buildings/" + building + "/assignments/fm.cork", token).statusCode();
			case "staff" -> get("/api/v1/staff?role=FACILITY_MANAGER", token).statusCode();
			default -> throw new IllegalArgumentException(endpoint);
		};
		assertThat(actual).isEqualTo(status);
	}

	@Test
	void buildingListIsScopedToTheCaller() {
		assertThat(codes(token("energy.manager"))).contains("CRK-01", "DUB-01", "GWY-01");
		assertThat(codes(token("viewer"))).contains("CRK-01", "DUB-01", "GWY-01");
		// Other test classes assign fm.cork to buildings of their own, so check the rule rather than a fixed list.
		var response = get("/api/v1/buildings", token("fm.cork"));
		List<JsonNode> visible = JSON.readTree(response.body()).valueStream().toList();
		assertThat(visible).extracting(b -> b.get("code").asString()).contains("CRK-01").doesNotContain("DUB-01",
				"GWY-01");
		assertThat(visible).allSatisfy(b -> assertThat(b.get("facilityManagers").valueStream().map(JsonNode::asString))
			.contains("fm.cork"));
		assertThat(get("/api/v1/buildings", token("ingestion")).statusCode()).isEqualTo(403);
	}

	@Test
	void assigningAndUnassigningChangesWhatAFacilityManagerSees() {
		String manager = token("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"ASG-01","name":"Assignment test","latitude":53.27,"longitude":-9.05,"stationId":"athenry"}
				""");
		String galway = token("fm.galway");
		assertThat(get("/api/v1/buildings/ASG-01", galway).statusCode()).isEqualTo(403);

		assertThat(put("/api/v1/buildings/ASG-01/assignments/fm.galway", manager).statusCode()).isEqualTo(204);
		assertThat(put("/api/v1/buildings/ASG-01/assignments/fm.galway", manager).statusCode()).isEqualTo(204); // idempotent

		assertThat(get("/api/v1/buildings/ASG-01", galway).statusCode()).isEqualTo(200);
		assertThat(codes(galway)).contains("ASG-01", "GWY-01").doesNotContain("CRK-01", "DUB-01");
		assertThat(JSON.readTree(get("/api/v1/buildings/ASG-01", manager).body()).get("facilityManagers")
			.valueStream().map(JsonNode::asString)).containsExactly("fm.galway");

		assertThat(delete("/api/v1/buildings/ASG-01/assignments/fm.galway", manager).statusCode()).isEqualTo(204);
		assertThat(get("/api/v1/buildings/ASG-01", galway).statusCode()).isEqualTo(403);
	}

	@Test
	void onlyKnownFacilityManagersCanBeAssigned() {
		String manager = token("energy.manager");
		assertThat(put("/api/v1/buildings/GWY-01/assignments/nobody", manager).statusCode()).isEqualTo(404);
		assertThat(put("/api/v1/buildings/GWY-01/assignments/viewer", manager).statusCode()).isEqualTo(400);
		assertThat(put("/api/v1/buildings/XXX-99/assignments/fm.cork", manager).statusCode()).isEqualTo(404);
	}

	@Test
	void aRequestRefreshesTheCallersStaffRowWithTheFixedDemoSubject() {
		jdbc.sql("UPDATE staff_member SET display_name = 'stale', last_seen_at = NULL WHERE username = 'fm.dublin'")
			.update();

		get("/api/v1/buildings", userToken("fm.dublin")); // a fresh token: no throttling entry from other tests yet

		Map<String, Object> row = jdbc.sql("SELECT * FROM staff_member WHERE username = 'fm.dublin'").query()
			.singleRow();
		assertThat(row.get("subject")).isEqualTo("0192a000-0000-7000-8000-000000020002"); // realm export id
		assertThat(row.get("display_name")).isEqualTo("Seán Demo");
		assertThat(row.get("last_seen_at")).isNotNull();
	}

	@Test
	void machineClientsDontBecomeStaff() {
		long before = staffCount();
		get("/api/v1/buildings", token("ingestion"));
		assertThat(staffCount()).isEqualTo(before);
		assertThat(jdbc.sql("SELECT count(*) FROM staff_member WHERE username LIKE 'service-account%'")
			.query(Long.class).single()).isZero();
	}

	@Test
	void staffListOffersFacilityManagersToAssign() {
		JsonNode staff = JSON.readTree(get("/api/v1/staff?role=FACILITY_MANAGER", token("energy.manager")).body());
		assertThat(staff.valueStream().map(m -> m.get("username").asString())).contains("fm.cork", "fm.dublin",
				"fm.galway").doesNotContain("viewer", "energy.manager");
		assertThat(get("/api/v1/staff?role=SOMETHING", token("energy.manager")).statusCode()).isEqualTo(400);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private static String token(String caller) {
		return TOKENS.computeIfAbsent(caller,
				c -> c.equals("ingestion") ? ingestionToken("readings:write") : userToken(c));
	}

	private static String consumption(String building, String granularity) {
		return "/api/v1/buildings/" + building + "/consumption?from=2026-10-01&to=2026-10-07&granularity="
				+ granularity;
	}

	private List<String> codes(String token) {
		var response = get("/api/v1/buildings", token);
		assertThat(response.statusCode()).isEqualTo(200);
		return JSON.readTree(response.body()).valueStream().map(b -> b.get("code").asString()).toList();
	}

	private long staffCount() {
		return jdbc.sql("SELECT count(*) FROM staff_member").query(Long.class).single();
	}

	private java.net.http.HttpResponse<String> put(String path, String token) {
		return send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).PUT(java.net.http.HttpRequest.BodyPublishers.noBody()).build());
	}

	private java.net.http.HttpResponse<String> delete(String path, String token) {
		return send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).DELETE().build());
	}
}
