package io.github.cgsaxto.energyops.buildings;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.Tariff;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tariffs with effective dates (BLD-03): one gap-free timeline per building, and every consumer picking the
 * version valid on its day, before and after a change. Phase 5 prices savings with the same lookup.
 */
class TariffIT extends IntegrationTestSupport {

	@Autowired
	BuildingDirectory directory;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void addingTariffsKeepsOneTimelineAndEachDayGetsItsVersion() {
		UUID building = building("TRA-01");
		assertThat(add("TRA-01", "2026-01-01", "0.25", "0.15", "0.25").statusCode()).isEqualTo(201);
		assertThat(add("TRA-01", "2026-10-10", "0.30", "0.18", "0.24").statusCode()).isEqualTo(201);
		assertThat(add("TRA-01", "2026-06-01", "0.27", "0.16", "0.25").statusCode()).isEqualTo(201); // in between

		List<JsonNode> periods = periods("TRA-01");
		assertThat(periods).extracting(p -> p.get("validFrom").asString() + ".."
				+ (p.get("validTo").isNull() ? "open" : p.get("validTo").asString()))
			.containsExactly("2026-01-01..2026-06-01", "2026-06-01..2026-10-10", "2026-10-10..open");

		assertThat(directory.tariffOn(building, LocalDate.of(2025, 12, 31))).isEmpty();
		assertThat(rate(building, "2026-05-31")).isEqualByComparingTo("0.25");
		assertThat(rate(building, "2026-06-01")).isEqualByComparingTo("0.27");
		assertThat(rate(building, "2026-10-09")).isEqualByComparingTo("0.27"); // the day before the change
		assertThat(rate(building, "2026-10-10")).isEqualByComparingTo("0.30"); // the day it takes effect
		assertThat(directory.tariffOn(building, LocalDate.of(2026, 10, 10)).orElseThrow().emissionFactorKgPerKwh())
			.isEqualByComparingTo("0.24");
	}

	@Test
	void caseCostsUseTheTariffValidOnTheFaultsFirstDay() throws Exception {
		UUID building = building("TRB-01");
		add("TRB-01", "2026-01-01", "0.25", "0.15", null);
		add("TRB-01", "2026-10-10", "0.30", "0.18", null);

		detect(building, "2026-10-03", "2026-10-04"); // before the change
		await(() -> occurrences(building).size() == 1, "the case");
		detect(building, "2026-10-17", "2026-10-18"); // after it
		await(() -> occurrences(building).size() == 2, "the second occurrence");

		assertThat(occurrences(building)).containsExactly("2026-10-03 83.84", "2026-10-17 100.60"); // 335.349 kWh
	}

	@Test
	void ratesAreValidatedDefaultedCorrectedAndAudited() throws Exception {
		building("TRC-01");
		HttpResponse<String> added = add("TRC-01", "2026-01-01", "0.25", "0.15", null);
		assertThat(added.statusCode()).isEqualTo(201);
		assertThat(JSON.readTree(added.body()).get("emissionFactorKgPerKwh").decimalValue()).isEqualByComparingTo("0.25");

		assertThat(add("TRC-01", "2026-01-01", "0.26", "0.15", null).statusCode()).isEqualTo(409); // same start
		assertThat(add("TRC-01", "2026-03-01", "-0.01", "0.15", null).statusCode()).isEqualTo(400);
		assertThat(add("TRC-01", "2026-03-01", "6", "0.15", null).statusCode()).isEqualTo(400);
		assertThat(add("TRC-01", null, "0.25", "0.15", null).statusCode()).isEqualTo(400);
		assertThat(add("TRC-01", "2026-03-01", "0.25", "0.15", "3").statusCode()).isEqualTo(400);
		assertThat(send(request("POST", "/api/v1/buildings/TRC-01/tariffs", userToken("fm.cork"),
				body("2026-03-01", "0.25", "0.15", null))).statusCode()).isEqualTo(403);

		HttpResponse<String> corrected = send(request("PUT", "/api/v1/buildings/TRC-01/tariffs/2026-01-01",
				userToken("energy.manager"), body(null, "0.2552", "0.15", "0.226")));
		assertThat(corrected.statusCode()).as(corrected.body()).isEqualTo(200);
		assertThat(periods("TRC-01")).hasSize(1);
		assertThat(periods("TRC-01").getFirst().get("dayRateEurPerKwh").decimalValue()).isEqualByComparingTo("0.2552");
		assertThat(send(request("PUT", "/api/v1/buildings/TRC-01/tariffs/2026-02-01", userToken("energy.manager"),
				body(null, "0.25", "0.15", null))).statusCode()).isEqualTo(404);

		await(() -> audit("TRC-01").contains("TARIFF_CORRECTED"), "audit");
		assertThat(audit("TRC-01")).containsSubsequence("TARIFF_CORRECTED", "TARIFF_ADDED");
	}

	@Test
	void facilityManagersReadTheirBuildingsTariffs() {
		assertThat(get("/api/v1/buildings/CRK-01/tariffs", userToken("fm.cork")).statusCode()).isEqualTo(200);
		assertThat(get("/api/v1/buildings/DUB-01/tariffs", userToken("fm.cork")).statusCode()).isEqualTo(403);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private UUID building(String code) {
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		return jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
	}

	private HttpResponse<String> add(String code, String from, String day, String night, String factor) {
		return send(request("POST", "/api/v1/buildings/" + code + "/tariffs", userToken("energy.manager"),
				body(from, day, night, factor)));
	}

	private static String body(String from, String day, String night, String factor) {
		return "{" + (from == null ? "" : "\"validFrom\":\"" + from + "\",") + "\"dayRateEurPerKwh\":" + day
				+ ",\"nightRateEurPerKwh\":" + night + (factor == null ? "" : ",\"emissionFactorKgPerKwh\":" + factor)
				+ "}";
	}

	private HttpRequest request(String method, String path, String token, String json) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
			.method(method, HttpRequest.BodyPublishers.ofString(json)).build();
	}

	private List<JsonNode> periods(String code) {
		return JSON.readTree(get("/api/v1/buildings/" + code + "/tariffs", userToken("energy.manager")).body())
			.valueStream().toList();
	}

	private BigDecimal rate(UUID building, String day) {
		return directory.tariffOn(building, LocalDate.parse(day)).map(Tariff::dayRateEurPerKwh).orElseThrow();
	}

	private void detect(UUID building, String first, String last) {
		AnomalyDetected event = new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building,
				"NON_WORKING_DAY_HIGH_USAGE", LocalDate.parse(first), LocalDate.parse(last), List.of(), new BigDecimal("460.422"),
				new BigDecimal("125.073"), new BigDecimal("335.349"), new BigDecimal("2.68"), null);
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
	}

	private List<String> occurrences(UUID building) {
		return jdbc.sql("""
				SELECT o.first_day, o.est_cost_eur FROM case_occurrence o JOIN anomaly_case c ON c.id = o.case_id
				WHERE c.building_id = ? ORDER BY o.first_day
				""").param(building).query((rs, n) -> rs.getString(1) + " " + rs.getBigDecimal(2).toPlainString()).list();
	}

	private List<String> audit(String code) {
		return JSON.readTree(get("/api/v1/audit?building=" + code, userToken("energy.manager")).body()).get("items")
			.valueStream().map(e -> e.get("action").asString()).toList();
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(100);
		}
	}
}
