package io.github.cgsaxto.energyops;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Organisation non-working days (BLD-05) reach all four places that use the working calendar: SLA dates, which
 * imported days need detection, the extract's day types and the consumption API. Each test removes its days again,
 * since the database is shared with other test classes.
 */
class WorkingCalendarIT extends IntegrationTestSupport {

	static final LocalDate TUE_20_OCT = LocalDate.of(2026, 10, 20);

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ImportService imports;

	@Autowired
	S3Client s3;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@AfterEach
	void removeOrganisationDays() {
		jdbc.sql("DELETE FROM organisation_non_working_day").update();
	}

	@Test
	void theEnergyManagerManagesNonWorkingDaysAndEveryChangeIsAudited() throws Exception {
		String manager = userToken("energy.manager");
		assertThat(put("2026-12-24", manager, "{\"note\":\"Christmas shutdown\"}").statusCode()).isEqualTo(200);
		assertThat(put("2026-12-24", manager, "{\"note\":\"Christmas shutdown (all offices)\"}").statusCode())
			.isEqualTo(200);
		assertThat(put("2026-12-29", userToken("fm.cork"), "{\"note\":\"x\"}").statusCode()).isEqualTo(403);
		assertThat(put("2026-12-29", manager, "{\"note\":\" \"}").statusCode()).isEqualTo(400);
		assertThat(put("not-a-date", manager, "{\"note\":\"x\"}").statusCode()).isEqualTo(400);

		JsonNode days = JSON.readTree(get("/api/v1/organisation/non-working-days?from=2026-12-01&to=2026-12-31",
				userToken("viewer")).body());
		assertThat(days).hasSize(1);
		assertThat(days.get(0).get("note").asString()).isEqualTo("Christmas shutdown (all offices)");

		assertThat(delete("2026-12-24", manager)).isEqualTo(204);
		assertThat(delete("2026-12-24", manager)).isEqualTo(404);

		await(() -> audit("2026-12-24").size() == 3, "three audit entries");
		assertThat(audit("2026-12-24")).containsExactly("NON_WORKING_DAY_REMOVED", "NON_WORKING_DAY_SET",
				"NON_WORKING_DAY_SET");
	}

	@Test
	void aNonWorkingDayPushesBackTheSlaOfACaseOpenedBeforeIt() throws Exception {
		LocalDate today = DublinTime.localDate(Clock.systemUTC().instant());
		LocalDate usualDue = OrganisationCalendar.irish().addWorkingDays(today, 1); // High: acknowledge in 1 day
		assertThat(put(usualDue.toString(), userToken("energy.manager"), "{\"note\":\"Office closed\"}").statusCode())
			.isEqualTo(200);

		UUID building = building("WCA-01", "10000001060", "fm.cork");
		tx.executeWithoutResult(s -> publisher.publishEvent(new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(),
				building, "NON_WORKING_DAY_HIGH_USAGE", LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(),
				new BigDecimal("460"), new BigDecimal("125"), new BigDecimal("335"), new BigDecimal("2.68"), null)));
		await(() -> jdbc.sql("SELECT count(*) FROM anomaly_case WHERE building_id = ?").param(building)
			.query(Long.class).single() == 1, "a case");

		LocalDate due = jdbc.sql("SELECT ack_due_on FROM anomaly_case WHERE building_id = ?").param(building)
			.query(LocalDate.class).single();
		assertThat(due).isEqualTo(OrganisationCalendar.irishWith(List.of(usualDue)).addWorkingDays(today, 1))
			.isAfter(usualDue);
		// The API's SLA standing counts with the same calendar: the next working day is the due date.
		String reference = jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building)
			.query(String.class).single();
		assertThat(JSON.readTree(get("/api/v1/cases/" + reference, userToken("fm.cork")).body()).get("sla")
			.get("status").asString()).isEqualTo("DUE_SOON");
	}

	@Test
	void aShutdownWeekdayIsDetectedExtractedAndChartedAsNonWorking() throws Exception {
		UUID building = building("WCB-01", "10000001061", "fm.cork");
		assertThat(put(TUE_20_OCT.toString(), userToken("energy.manager"), "{\"note\":\"Office move\"}").statusCode())
			.isEqualTo(200);

		// Readings for the shutdown Tuesday get a detection job, as a weekend's would ...
		upload("WCB-01", "10000001061", TUE_20_OCT);
		await(() -> !jobs(building).isEmpty(), "a detection job for the shutdown day");
		Map<String, Object> job = jobs(building).getFirst();
		assertThat(job.get("evaluation_from").toString()).isEqualTo("2026-10-20");
		assertThat(job.get("evaluation_to").toString()).isEqualTo("2026-10-20");

		// ... whose extract calls the day NON_WORKING and unoccupied ...
		String csv = gunzip(s3.getObjectAsBytes(r -> r.bucket(BUCKET).key((String) job.get("extract_key"))).asByteArray());
		List<String> shutdownRows = csv.lines().filter(l -> l.contains(",2026-10-20,")).toList();
		assertThat(shutdownRows).hasSize(24).allSatisfy(l -> assertThat(l).contains(",NON_WORKING,false,"));

		// ... and the consumption API marks it too.
		JsonNode day = JSON.readTree(get("/api/v1/buildings/WCB-01/consumption?from=2026-10-20&to=2026-10-20",
				userToken("fm.cork")).body()).get("points").get(0);
		assertThat(day.get("dayType").asString()).isEqualTo("NON_WORKING");

		// An ordinary Wednesday still needs no detection job.
		upload("WCB-01", "10000001061", TUE_20_OCT.plusDays(1));
		Thread.sleep(2000);
		assertThat(jobs(building)).hasSize(1);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private UUID building(String code, String mprn, String... facilityManagers) {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		for (String fm : facilityManagers) {
			send(HttpRequest.newBuilder(URI.create(url("/api/v1/buildings/" + code + "/assignments/" + fm)))
				.header("Authorization", "Bearer " + manager).PUT(HttpRequest.BodyPublishers.noBody()).build());
		}
		return jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
	}

	private void upload(String code, String mprn, LocalDate day) {
		HttpResponse<String> response = upload("/api/v1/imports", ingestionToken("readings:write"),
				code + "-" + day + ".csv", SyntheticHdf.file(SyntheticHdf.lines(mprn, day, day, "kW", false)), Map.of());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		imports.processPending();
	}

	private List<Map<String, Object>> jobs(UUID building) {
		return jdbc.sql("SELECT * FROM analysis_job WHERE building_id = ? ORDER BY created_at").param(building).query()
			.listOfRows();
	}

	private static String gunzip(byte[] gzip) throws java.io.IOException {
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private List<String> audit(String day) {
		return JSON.readTree(get("/api/v1/audit?building=" + day, userToken("energy.manager")).body()).get("items")
			.valueStream().map(e -> e.get("action").asString()).toList();
	}

	private HttpResponse<String> put(String day, String token, String body) {
		return send(HttpRequest.newBuilder(URI.create(url("/api/v1/organisation/non-working-days/" + day)))
			.header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
			.PUT(HttpRequest.BodyPublishers.ofString(body)).build());
	}

	private int delete(String day, String token) {
		return send(HttpRequest.newBuilder(URI.create(url("/api/v1/organisation/non-working-days/" + day)))
			.header("Authorization", "Bearer " + token).DELETE().build()).statusCode();
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(200);
		}
	}
}
