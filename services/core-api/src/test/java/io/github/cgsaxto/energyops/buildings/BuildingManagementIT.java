package io.github.cgsaxto.energyops.buildings;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** The rest of building and meter management (BLD-01, BLD-02): updates, guarded removals, audit. */
class BuildingManagementIT extends IntegrationTestSupport {

	static final String UPDATE = """
			{"name":"%s","eircode":"T12 AB34","floorAreaM2":950,"latitude":51.9,"longitude":-8.47,
			 "stationId":"%s","openingTime":"%s","closingTime":"%s"}
			""";

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ImportService imports;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void aBuildingIsCreatedWithOperatingHoursAndUpdatedWithAnAuditedDiff() throws Exception {
		String manager = userToken("energy.manager");
		assertThat(create("BMA-01", "\"openingTime\":\"18:00\",\"closingTime\":\"08:00\"").statusCode()).isEqualTo(400);
		HttpResponse<String> created = create("BMA-01", "\"openingTime\":\"07:30\",\"closingTime\":\"18:30\"");
		assertThat(created.statusCode()).isEqualTo(201);
		assertThat(JSON.readTree(created.body()).get("openingTime").asString()).isEqualTo("07:30:00");

		HttpResponse<String> updated = put("/api/v1/buildings/BMA-01", manager,
				UPDATE.formatted("Cork annex", "cork-airport", "08:00", "18:30"));
		assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
		JsonNode b = JSON.readTree(updated.body());
		assertThat(b.get("name").asString()).isEqualTo("Cork annex");
		assertThat(b.get("openingTime").asString()).isEqualTo("08:00:00");

		assertThat(put("/api/v1/buildings/BMA-01", manager, UPDATE.formatted("x", "nowhere", "08:00", "18:00"))
			.statusCode()).isEqualTo(404);
		assertThat(put("/api/v1/buildings/BMA-01", manager, UPDATE.formatted("x", "cork-airport", "18:00", "08:00"))
			.statusCode()).isEqualTo(400);
		assertThat(put("/api/v1/buildings/BMA-01", userToken("fm.cork"), UPDATE.formatted("x", "cork-airport", "08:00",
				"18:00")).statusCode()).isEqualTo(403);

		await(() -> audit("BMA-01").stream().anyMatch(e -> e.get("action").asString().equals("BUILDING_UPDATED")));
		JsonNode change = audit("BMA-01").stream().filter(e -> e.get("action").asString().equals("BUILDING_UPDATED"))
			.findFirst().orElseThrow().get("details");
		assertThat(change.get("name").asString()).isEqualTo("BMA-01 -> Cork annex");
		assertThat(change.get("openingTime").asString()).isEqualTo("07:30 -> 08:00");
		assertThat(change.has("closingTime")).isFalse(); // unchanged fields aren't listed
	}

	@Test
	void aMistakenBuildingIsRemovedWithItsMetersTariffsAndAssignments() throws Exception {
		String manager = userToken("energy.manager");
		create("BMB-01", null);
		postJson("/api/v1/buildings/BMB-01/meters", manager, "{\"mprn\":\"10000001070\",\"serialNumber\":\"S-1\"}");
		postJson("/api/v1/buildings/BMB-01/tariffs", manager,
				"{\"validFrom\":\"2026-01-01\",\"dayRateEurPerKwh\":0.25,\"nightRateEurPerKwh\":0.15}");
		put("/api/v1/buildings/BMB-01/assignments/fm.cork", manager, "");

		HttpResponse<String> meter = put("/api/v1/buildings/BMB-01/meters/10000001070", manager,
				"{\"serialNumber\":\"S-2\"}");
		assertThat(meter.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(meter.body()).get("meters").get(0).get("serialNumber").asString()).isEqualTo("S-2");

		assertThat(delete("/api/v1/buildings/BMB-01", manager)).isEqualTo(409); // meters first
		assertThat(delete("/api/v1/buildings/BMB-01/meters/10000001070", manager)).isEqualTo(204);
		assertThat(delete("/api/v1/buildings/BMB-01/meters/10000001070", manager)).isEqualTo(404);
		assertThat(delete("/api/v1/buildings/BMB-01", manager)).isEqualTo(204);
		assertThat(get("/api/v1/buildings/BMB-01", manager).statusCode()).isEqualTo(404);

		await(() -> audit("BMB-01").stream().anyMatch(e -> e.get("action").asString().equals("BUILDING_DELETED")));
		assertThat(audit("BMB-01")).extracting(e -> e.get("action").asString()).containsSubsequence("BUILDING_DELETED",
				"METER_REMOVED", "METER_UPDATED");
	}

	@Test
	void historyKeepsItsMetersAndBuildings() throws Exception {
		String manager = userToken("energy.manager");
		create("BMC-01", null);
		postJson("/api/v1/buildings/BMC-01/meters", manager, "{\"mprn\":\"10000001071\"}");
		upload("/api/v1/imports", ingestionToken("readings:write"), "BMC-01.csv",
				SyntheticHdf.file(SyntheticHdf.lines("10000001071", LocalDate.of(2026, 10, 6), LocalDate.of(2026, 10, 6),
						"kW", false)), Map.of());
		imports.processPending();
		await(() -> jdbc.sql("SELECT count(*) FROM meter_reading r JOIN meter m ON m.id = r.meter_id WHERE m.mprn = ?")
			.param("10000001071").query(Long.class).single() > 0);

		assertThat(delete("/api/v1/buildings/BMC-01/meters/10000001071", manager)).isEqualTo(409); // has readings

		create("BMD-01", null); // no meters, but a case refers to it
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = 'BMD-01'").query(UUID.class).single();
		tx.executeWithoutResult(s -> publisher.publishEvent(new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(),
				building, "NON_WORKING_DAY_HIGH_USAGE", LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(),
				new BigDecimal("460"), new BigDecimal("125"), new BigDecimal("335"), new BigDecimal("2.68"), null)));
		await(() -> jdbc.sql("SELECT count(*) FROM anomaly_case WHERE building_id = ?").param(building)
			.query(Long.class).single() == 1);

		assertThat(delete("/api/v1/buildings/BMD-01", manager)).isEqualTo(409);
		assertThat(get("/api/v1/buildings/BMD-01", manager).statusCode()).isEqualTo(200); // still there
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private HttpResponse<String> create(String code, String hours) {
		return postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"%s}
				""".formatted(code, code, hours == null ? "" : "," + hours));
	}

	private HttpResponse<String> put(String path, String token, String body) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
			.PUT(HttpRequest.BodyPublishers.ofString(body)).build());
	}

	private int delete(String path, String token) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).DELETE().build()).statusCode();
	}

	private List<JsonNode> audit(String code) {
		return JSON.readTree(get("/api/v1/audit?building=" + code, userToken("energy.manager")).body()).get("items")
			.valueStream().toList();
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
