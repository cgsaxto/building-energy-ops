package io.github.cgsaxto.energyops.verification.internal;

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

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * VER-01 through the real case flow: Aoife resolves on Thu 8 Oct 2026 14:10, the reporting period is 9-22 Oct,
 * and the verification runs once 22 Oct has arrived for every meter. The analytics side is replaced by publishing
 * its result event (VerificationJobIT covers the pipeline itself).
 */
class VerificationIT extends IntegrationTestSupport {

	static final LocalDate REPORTING_END = LocalDate.of(2026, 10, 22);

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ImportService imports;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Autowired
	VerificationService verifications;

	@Test
	void resolvingSchedulesTheBaselineAndReportingPeriods() throws Exception {
		Fixture f = resolvedCase("VFA-01", "10000001080");

		Map<String, Object> v = verification(f.building());
		assertThat(v.get("status")).isEqualTo("SCHEDULED");
		assertThat(v.get("case_reference")).isEqualTo(f.reference());
		assertThat(v.get("job_id")).isNull();
		assertThat(v.get("first_affected_day").toString()).isEqualTo("2026-10-03");
		assertThat(v.get("baseline_from").toString()).isEqualTo("2026-08-08");
		assertThat(v.get("baseline_to").toString()).isEqualTo("2026-10-02");
		assertThat(v.get("reporting_from").toString()).isEqualTo("2026-10-09");
		assertThat(v.get("reporting_to").toString()).isEqualTo("2026-10-22");
		assertThat((Long) v.get("seed")).isNotNegative();
	}

	@Test
	void itRunsOnlyOnceTheReportingPeriodsLastDayHasArrived() throws Exception {
		Fixture f = resolvedCase("VFB-01", "10000001081");

		importDay(f, REPORTING_END.minusDays(1), 48);
		importDay(f, REPORTING_END, 20); // the last day, only partly delivered
		Thread.sleep(1500);
		assertThat(verification(f.building()).get("status")).isEqualTo("SCHEDULED");

		importDay(f, REPORTING_END, 48);

		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");
		assertThat(jdbc.sql("SELECT kind FROM analysis_job WHERE id = ?").param(job).query(String.class).single())
			.isEqualTo("VERIFICATION");
	}

	@Test
	void aCaseResolvedAfterItsDataArrivedIsVerifiedStraightAway() throws Exception {
		Fixture f = openCase("VFC-01", "10000001082");
		importDay(f, REPORTING_END, 48);

		resolve(f);

		assertThat(verification(f.building()).get("status")).isEqualTo("RUNNING");
	}

	@Test
	void theAnalysisResultCompletesTheVerification() throws Exception {
		Fixture f = resolvedCase("VFD-01", "10000001083");
		importDay(f, REPORTING_END, 48);
		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");

		publish(result(job));

		await(() -> "COMPLETED".equals(verification(f.building()).get("status")), "the result");
		Map<String, Object> v = verification(f.building());
		assertThat(v.get("recovery_outcome")).isEqualTo("RECOVERED");
		assertThat(v.get("savings_status")).isEqualTo("INDICATIVE");
		assertThat((BigDecimal) v.get("avoided_kwh")).isEqualByComparingTo("706.834");
		assertThat((BigDecimal) v.get("fault_excess_kwh_per_day")).isEqualByComparingTo("167.674");
		assertThat(v.get("weather_adjusted")).isEqualTo(false);
		assertThat(v.get("completed_at")).isNotNull();
	}

	@Test
	void aJobTheWatchdogGaveUpOnFailsTheVerification() throws Exception {
		Fixture f = resolvedCase("VFE-01", "10000001084");
		importDay(f, REPORTING_END, 48);
		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");

		publish(new AnalysisJobFailed(job, f.building(), "No result after 3 requests"));

		await(() -> "FAILED".equals(verification(f.building()).get("status")), "the failure");
		assertThat(verification(f.building()).get("failure_reason")).isEqualTo("No result after 3 requests");
	}

	@Test
	void verificationsWaitingTooLongRunWithWhateverDataThereIs() throws Exception {
		Fixture f = resolvedCase("VFF-01", "10000001085"); // nothing of 9-22 Oct is ever imported

		verifications.runOverdue(REPORTING_END.plusDays(2), OverdueVerifications.GRACE_DAYS);
		assertThat(verification(f.building()).get("status")).isEqualTo("SCHEDULED"); // still within the grace days

		verifications.runOverdue(REPORTING_END.plusDays(4), OverdueVerifications.GRACE_DAYS);
		assertThat(verification(f.building()).get("status")).isEqualTo("RUNNING");
	}

	@Test
	void dataQualityCasesAreNotVerifiedByAnalysis() throws Exception {
		UUID building = building("VFG-01", "10000001086");
		UUID meter = jdbc.sql("SELECT id FROM meter WHERE mprn = '10000001086'").query(UUID.class).single();
		publish(new DataQualityIssueFound(UUID.randomUUID(), meter, building, "MISSING_INTERVALS",
				LocalDate.of(2026, 10, 13), null));
		String reference = awaitCase(building);
		String manager = userToken("energy.manager"); // data-quality cases go to the energy manager
		post(reference, "acknowledge", manager, etag(reference, manager), null);
		HttpResponse<String> resolved = post(reference, "resolve", manager, etag(reference, manager),
				"{\"rootCause\":\"METER_OR_DATA\",\"actionTaken\":\"Meter reset\"}");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);

		assertThat(jdbc.sql("SELECT count(*) FROM verification WHERE building_id = ?").param(building)
			.query(Long.class).single()).isZero();
	}

	// --- Fixtures -----------------------------------------------------------------------------------

	record Fixture(UUID building, String mprn, String reference) {
	}

	private Fixture resolvedCase(String code, String mprn) throws Exception {
		Fixture f = openCase(code, mprn);
		resolve(f);
		return f;
	}

	private Fixture openCase(String code, String mprn) throws Exception {
		UUID building = building(code, mprn);
		publish(new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building, "NON_WORKING_DAY_HIGH_USAGE",
				LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), new BigDecimal("460.422"),
				new BigDecimal("125.073"), new BigDecimal("335.349"), new BigDecimal("2.68"), null));
		return new Fixture(building, mprn, awaitCase(building));
	}

	private void resolve(Fixture f) {
		String aoife = userToken("fm.cork");
		assertThat(post(f.reference(), "acknowledge", aoife, etag(f.reference(), aoife), null).statusCode())
			.isEqualTo(200);
		HttpResponse<String> resolved = post(f.reference(), "resolve", aoife, etag(f.reference(), aoife), """
				{"rootCause":"HVAC_SCHEDULE","actionTaken":"Restored the weekend setback",
				 "resolvedAt":"2026-10-08T13:10:00Z"}
				""");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
	}

	private UUID building(String code, String mprn) {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		send(HttpRequest.newBuilder(URI.create(url("/api/v1/buildings/" + code + "/assignments/fm.cork")))
			.header("Authorization", "Bearer " + manager).PUT(HttpRequest.BodyPublishers.noBody()).build());
		return jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
	}

	/** Uploads the first {@code intervals} half-hours of the day (SyntheticHdf lists them newest first). */
	private void importDay(Fixture f, LocalDate day, int intervals) {
		List<String> lines = SyntheticHdf.lines(f.mprn(), day, day, "kW", false);
		List<String> part = lines.subList(lines.size() - intervals, lines.size());
		HttpResponse<String> response = upload("/api/v1/imports", ingestionToken("readings:write"),
				f.mprn() + "-" + day + "-" + intervals + ".csv", SyntheticHdf.file(part), Map.of());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		imports.processPending();
	}

	private static VerificationAnalysed result(UUID job) {
		return new VerificationAnalysed(job, "jobs/" + job + "/results.json", "fake", 42,
				new VerificationAnalysed.Model("FITTED", new BigDecimal("0.06"), BigDecimal.ZERO, true, false),
				"RECOVERED", new VerificationAnalysed.Fault(2, 2, new BigDecimal("167.674")),
				new VerificationAnalysed.Reporting(4, 4, BigDecimal.ONE, new BigDecimal("-9.034"),
						new BigDecimal("-13.066"), new BigDecimal("-5.08"), BigDecimal.ONE, new BigDecimal("167.674"),
						false, BigDecimal.ZERO),
				new VerificationAnalysed.Savings("INDICATIVE", 2, 1, false, new BigDecimal("706.834"), null, null,
						new BigDecimal("176.709")),
				new VerificationAnalysed.Naive(new BigDecimal("230.211"), new BigDecimal("59.752"), 2, 4), List.of());
	}

	private void publish(Object event) {
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
	}

	private Map<String, Object> verification(UUID building) {
		return jdbc.sql("SELECT * FROM verification WHERE building_id = ?").param(building).query().singleRow();
	}

	private String awaitCase(UUID building) throws InterruptedException {
		await(() -> jdbc.sql("SELECT count(*) FROM anomaly_case WHERE building_id = ?").param(building)
			.query(Long.class).single() == 1, "a case");
		return jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building).query(String.class)
			.single();
	}

	private String etag(String reference, String token) {
		return get("/api/v1/cases/" + reference, token).headers().firstValue("ETag").orElseThrow();
	}

	private HttpResponse<String> post(String reference, String action, String token, String ifMatch, String body) {
		return send(HttpRequest.newBuilder(URI.create(url("/api/v1/cases/" + reference + "/" + action)))
			.header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
			.header("If-Match", ifMatch)
			.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
			.build());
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
