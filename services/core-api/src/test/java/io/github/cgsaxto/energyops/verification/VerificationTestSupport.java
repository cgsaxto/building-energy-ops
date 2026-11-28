package io.github.cgsaxto.energyops.verification;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cork's case through the real flow up to a verification (VerificationIT), shared with tests of what follows a
 * verification (ReportIT): Aoife resolves on Thu 8 Oct 2026 14:10, the reporting period is 9-22 Oct, and the
 * analytics side is replaced by publishing its result event.
 */
public abstract class VerificationTestSupport extends IntegrationTestSupport {

	protected static final LocalDate REPORTING_END = LocalDate.of(2026, 10, 22);

	@Autowired
	protected JdbcClient jdbc;

	@Autowired
	protected ImportService imports;

	@Autowired
	protected TransactionTemplate tx;

	@Autowired
	protected ApplicationEventPublisher publisher;

	protected List<String> statuses(Fixture f) {
		return jdbc.sql("SELECT status FROM verification WHERE building_id = ? ORDER BY created_at, id")
			.param(f.building()).query(String.class).list();
	}

	protected UUID runningJob(Fixture f) {
		return jdbc.sql("SELECT job_id FROM verification WHERE building_id = ? AND status = 'RUNNING'")
			.param(f.building()).query(UUID.class).single();
	}

	protected List<String> scheduledUntil(Fixture f) {
		return jdbc.sql("SELECT reporting_to FROM verification WHERE building_id = ? AND status = 'SCHEDULED'")
			.param(f.building()).query(String.class).list();
	}

	protected List<String> notifications(String reference) {
		return jdbc.sql("""
				SELECT recipient_subject FROM notification WHERE kind = 'VERIFICATION_RESULT' AND payload::text LIKE ?
				""").param("%" + reference + "%").query(String.class).list();
	}

	// --- Fixtures -----------------------------------------------------------------------------------

	public record Fixture(UUID building, String mprn, String reference) {
	}

	protected Fixture resolvedCase(String code, String mprn) throws Exception {
		Fixture f = openCase(code, mprn);
		resolve(f);
		return f;
	}

	protected Fixture openCase(String code, String mprn) throws Exception {
		UUID building = building(code, mprn);
		publish(new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building, "NON_WORKING_DAY_HIGH_USAGE",
				LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(), new BigDecimal("460.422"),
				new BigDecimal("125.073"), new BigDecimal("335.349"), new BigDecimal("2.68"), null));
		return new Fixture(building, mprn, awaitCase(building));
	}

	protected void resolve(Fixture f) {
		String aoife = userToken("fm.cork");
		assertThat(post(f.reference(), "acknowledge", aoife, etag(f.reference(), aoife), null).statusCode())
			.isEqualTo(200);
		HttpResponse<String> resolved = post(f.reference(), "resolve", aoife, etag(f.reference(), aoife), """
				{"rootCause":"HVAC_SCHEDULE","actionTaken":"Restored the weekend setback",
				 "resolvedAt":"2026-10-08T13:10:00Z"}
				""");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
	}

	protected UUID building(String code, String mprn) {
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
	protected void importDay(Fixture f, LocalDate day, int intervals) {
		importDay(f, day, intervals, "kW");
	}

	/** In kWh instead of kW the same numbers mean twice the energy: a revision of an imported day. */
	protected void reviseDay(Fixture f, LocalDate day) {
		importDay(f, day, 48, "kWh");
	}

	protected void importDay(Fixture f, LocalDate day, int intervals, String unit) {
		List<String> lines = SyntheticHdf.lines(f.mprn(), day, day, unit, false);
		List<String> part = lines.subList(lines.size() - intervals, lines.size());
		HttpResponse<String> response = upload("/api/v1/imports", ingestionToken("readings:write"),
				f.mprn() + "-" + day + "-" + intervals + unit + ".csv", SyntheticHdf.file(part), Map.of());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		imports.processPending();
	}

	protected static VerificationAnalysed result(UUID job) {
		return result(job, "RECOVERED", List.of());
	}

	/** Cork's figures; four reporting days of 170 kWh avoided each when {@code days} lists them. */
	protected static VerificationAnalysed result(UUID job, String outcome, List<VerificationAnalysed.Day> days) {
		boolean insufficient = outcome.equals("INSUFFICIENT_DATA");
		boolean faultPersists = outcome.equals("NOT_RECOVERED") || outcome.equals("WORSENED");
		return new VerificationAnalysed(job, "jobs/" + job + "/results.json", "fake", 42,
				new VerificationAnalysed.Model("FITTED", new BigDecimal("0.06"), BigDecimal.ZERO, true, false),
				outcome, new VerificationAnalysed.Fault(2, 2, new BigDecimal("167.674")),
				new VerificationAnalysed.Reporting(4, insufficient ? 1 : 4, BigDecimal.ONE, new BigDecimal("-9.034"),
						new BigDecimal("-13.066"), new BigDecimal("-5.08"), BigDecimal.ONE, new BigDecimal("167.674"),
						false, BigDecimal.ZERO),
				insufficient || faultPersists
						? new VerificationAnalysed.Savings("NOT_ESTIMABLE",
								insufficient ? "INSUFFICIENT_DATA" : "FAULT_NOT_RECOVERED", 2, 0, false, null, null,
								null, null, null, null, null)
						: new VerificationAnalysed.Savings("INDICATIVE", null, 2, 1, false, new BigDecimal("706.834"),
								null, null, new BigDecimal("170"), null, null, null),
				new VerificationAnalysed.Naive(new BigDecimal("230.211"), new BigDecimal("59.752"), 2, 4), days);
	}

	/**
	 * Cork's fault weekend, then four reporting days of 170 kWh avoided each. Pricing reads only the reporting days'
	 * avoided kWh; the actual and expected values are for the case's before/after chart (UI-03).
	 */
	protected static List<VerificationAnalysed.Day> verifiedDays() {
		List<VerificationAnalysed.Day> days = new ArrayList<>();
		for (String d : List.of("2026-10-03", "2026-10-04")) {
			days.add(new VerificationAnalysed.Day(LocalDate.parse(d), "FAULT", true, new BigDecimal("232.5"),
					new BigDecimal("64.8"), new BigDecimal("167.7"), null));
		}
		for (String d : List.of("2026-10-10", "2026-10-11", "2026-10-17", "2026-10-18")) {
			days.add(new VerificationAnalysed.Day(LocalDate.parse(d), "REPORTING", true, new BigDecimal("59.8"),
					new BigDecimal("62.1"), new BigDecimal("-2.3"), new BigDecimal("170")));
		}
		return days;
	}

	/** Imports the last reporting day and waits for the verification to run; returns its job. */
	protected UUID running(Fixture f, LocalDate reportingEnd) throws Exception {
		importDay(f, reportingEnd, 48);
		await(() -> jdbc.sql("SELECT count(*) FROM verification WHERE building_id = ? AND status = 'RUNNING'")
			.param(f.building()).query(Long.class).single() == 1, "a running verification");
		return jdbc.sql("SELECT job_id FROM verification WHERE building_id = ? AND status = 'RUNNING'")
			.param(f.building()).query(UUID.class).single();
	}

	protected Map<String, Object> caseRow(Fixture f) {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE building_id = ?").param(f.building()).query().singleRow();
	}

	protected List<String> history(Fixture f) {
		return jdbc.sql("""
				SELECT e.kind FROM case_event e JOIN anomaly_case c ON c.id = e.case_id WHERE c.building_id = ?
				ORDER BY e.seq
				""").param(f.building()).query(String.class).list();
	}

	protected void publish(Object event) {
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
	}

	protected Map<String, Object> verification(UUID building) {
		return jdbc.sql("SELECT * FROM verification WHERE building_id = ?").param(building).query().singleRow();
	}

	protected String awaitCase(UUID building) throws InterruptedException {
		await(() -> jdbc.sql("SELECT count(*) FROM anomaly_case WHERE building_id = ?").param(building)
			.query(Long.class).single() == 1, "a case");
		return jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building).query(String.class)
			.single();
	}

	protected String etag(String reference, String token) {
		return get("/api/v1/cases/" + reference, token).headers().firstValue("ETag").orElseThrow();
	}

	protected HttpResponse<String> post(String reference, String action, String token, String ifMatch, String body) {
		return send(HttpRequest.newBuilder(URI.create(url("/api/v1/cases/" + reference + "/" + action)))
			.header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
			.header("If-Match", ifMatch)
			.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
			.build());
	}

	protected String url(String path) {
		return "http://localhost:" + port + path;
	}

	protected static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(200);
		}
	}
}
