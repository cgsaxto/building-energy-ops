package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.internal.AnalysisResultService.Completion;
import io.github.cgsaxto.energyops.analysis.internal.AnalysisResultService.Outcome;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * The consumption API (UI-02) over real imports and applied results. Results are applied by calling the
 * service, not via SQS: the queue path is AnalysisPipelineIT's subject.
 */
class ConsumptionIT extends IntegrationTestSupport {

	static final LocalDate FRI = LocalDate.of(2026, 10, 2);

	static final LocalDate SAT = LocalDate.of(2026, 10, 3);

	static final LocalDate SUN = LocalDate.of(2026, 10, 4);

	@Autowired
	ImportService imports;

	@Autowired
	AnalysisResultService results;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	@Test
	void hoursAndDaysCombineReadingsWithTheNewestJobsExpectations() throws Exception {
		List<UUID> jobs = weekendJobs("CNA-01", "10000000980");
		UUID saturdayOnly = jobs.get(0);
		UUID weekend = jobs.get(1); // created later, so newer
		assertThat(weekend).isGreaterThan(saturdayOnly);

		assertThat(apply(weekend, expectedHours(SAT, SUN, "2.0"))).isEqualTo(Outcome.APPLIED);
		// A late result of the older job must not overwrite the newer job's Saturday.
		assertThat(apply(saturdayOnly, expectedHours(SAT, SAT, "1.0"))).isEqualTo(Outcome.APPLIED);

		JsonNode hourly = json(get("/api/v1/buildings/CNA-01/consumption?from=2026-10-02&to=2026-10-04&granularity=hour",
				userToken("energy.manager")));
		assertThat(hourly.get("granularity").asString()).isEqualTo("hour");
		assertThat(hourly.get("meters").asInt()).isEqualTo(1);
		JsonNode points = hourly.get("points");
		assertThat(points).hasSize(72);

		JsonNode friday = points.get(10);
		assertThat(friday.get("dayType").asString()).isEqualTo("WORKING");
		assertThat(friday.get("actualKwh").isNull()).isTrue(); // nothing imported for Friday
		assertThat(friday.get("expectedKwh").isNull()).isTrue();

		for (int i = 24; i < 72; i++) {
			JsonNode hour = points.get(i);
			Instant start = Instant.parse(hour.get("start").asString());
			assertThat(hour.get("dayType").asString()).isEqualTo("NON_WORKING");
			assertThat(hour.get("complete").asBoolean()).isTrue();
			assertThat(hour.get("actualKwh").decimalValue()).isEqualByComparingTo(actualKwh(start));
			assertThat(hour.get("expectedKwh").decimalValue()).isEqualByComparingTo("2.0");
			assertThat(hour.get("lowerKwh").decimalValue()).isEqualByComparingTo("1.0");
			assertThat(hour.get("upperKwh").decimalValue()).isEqualByComparingTo("3.0");
		}
		assertThat(points.get(24).get("start").asString()).isEqualTo("2026-10-02T23:00:00Z"); // Saturday 00:00 IST
		assertThat(points.get(24).get("localHour").asInt()).isZero();

		JsonNode daily = json(get("/api/v1/buildings/CNA-01/consumption?from=2026-10-02&to=2026-10-04",
				userToken("energy.manager")));
		assertThat(daily.get("granularity").asString()).isEqualTo("day");
		JsonNode days = daily.get("points");
		assertThat(days).hasSize(3);
		assertThat(days.get(0).get("expectedKwh").isNull()).isTrue();
		assertThat(days.get(1).get("localDate").asString()).isEqualTo("2026-10-03");
		assertThat(days.get(1).get("actualKwh").decimalValue()).isEqualByComparingTo(actualKwh(SAT));
		assertThat(days.get(1).get("expectedKwh").decimalValue()).isEqualByComparingTo("48.0");
		assertThat(days.get(1).get("lowerKwh").isNull()).isTrue();

		// Without a period: the latest days up to the building's last day with readings (Sunday here).
		JsonNode latest = json(get("/api/v1/buildings/CNA-01/consumption?granularity=hour", userToken("energy.manager")));
		assertThat(latest.get("to").asString()).isEqualTo("2026-10-04");
		assertThat(latest.get("from").asString()).isEqualTo("2026-09-21"); // 14 days
		JsonNode latestDays = json(get("/api/v1/buildings/CNA-01/consumption?to=2026-10-03",
				userToken("energy.manager")));
		assertThat(latestDays.get("from").asString()).isEqualTo("2026-07-06"); // 90 days
		assertThat(latestDays.get("points")).hasSize(90);
	}

	@Test
	void expectationsOutsideTheJobsEvaluationWindowRejectTheWholeResult() throws Exception {
		UUID saturdayOnly = weekendJobs("CNB-01", "10000000981").get(0);

		String sha = writeResult(saturdayOnly, expectedHours(SAT, SUN, "2.0")); // Sunday isn't this job's

		assertThatExceptionOfType(InvalidAnalysisResultException.class)
			.isThrownBy(() -> results.apply(new Completion(saturdayOnly, key(saturdayOnly), sha)))
			.withMessageContaining("outside the evaluation window");
		assertThat(jdbc.sql("SELECT status FROM analysis_job WHERE id = ?").param(saturdayOnly).query(String.class)
			.single()).isEqualTo("QUEUED");
		assertThat(jdbc.sql("SELECT count(*) FROM expected_consumption WHERE job_id = ?").param(saturdayOnly)
			.query(Long.class).single()).isZero();
	}

	@Test
	void hourlyDataIsForManagersOfTheBuildingAndViewersOnlySeeDays() {
		String path = "/api/v1/buildings/CRK-01/consumption?from=2026-10-01&to=2026-10-07";
		assertThat(get(path, userToken("energy.manager")).statusCode()).isEqualTo(200);
		assertThat(get(path + "&granularity=hour", userToken("energy.manager")).statusCode()).isEqualTo(200);
		assertThat(get(path + "&granularity=hour", userToken("fm.cork")).statusCode()).isEqualTo(200);
		assertThat(get(path, userToken("fm.dublin")).statusCode()).isEqualTo(403); // not their building
		assertThat(get(path, userToken("viewer")).statusCode()).isEqualTo(200);
		assertThat(get(path + "&granularity=hour", userToken("viewer")).statusCode()).isEqualTo(403); // T5
		assertThat(get(path, ingestionToken("readings:write")).statusCode()).isEqualTo(403);
		assertThat(get(path, null).statusCode()).isEqualTo(401);
	}

	@Test
	void invalidRequestsAreProblemDetails() {
		String manager = userToken("energy.manager");
		HttpResponse<String> unknown = get("/api/v1/buildings/XXX-99/consumption?from=2026-10-01&to=2026-10-02", manager);
		assertThat(unknown.statusCode()).isEqualTo(404);
		assertThat(unknown.headers().firstValue("Content-Type")).hasValueSatisfying(
				t -> assertThat(t).startsWith("application/problem+json"));
		assertThat(get("/api/v1/buildings/CRK-01/consumption?from=2026-10-01&to=2026-11-01&granularity=hour", manager)
			.statusCode()).isEqualTo(400); // 32 days of hours
		assertThat(get("/api/v1/buildings/CRK-01/consumption?from=2026-10-02&to=2026-10-01", manager).statusCode())
			.isEqualTo(400);
		assertThat(get("/api/v1/buildings/CRK-01/consumption?from=2026-10-01&to=2026-10-02&granularity=week", manager)
			.statusCode()).isEqualTo(400);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	/** Saturday's file, then Sunday's: a job for [Sat] and a newer one for [Sat, Sun] (DetectionWindows). */
	private List<UUID> weekendJobs(String code, String mprn) throws Exception {
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", userToken("energy.manager"), "{\"mprn\":\"" + mprn + "\"}");
		for (LocalDate day : List.of(SAT, SUN)) {
			upload("/api/v1/imports", ingestionToken("readings:write"), code + "-" + day + ".csv",
					SyntheticHdf.file(SyntheticHdf.lines(mprn, day, day, "kW", false)), Map.of());
			imports.processPending();
			int expected = day.equals(SAT) ? 1 : 2;
			await(() -> jobIds(code).size() >= expected);
		}
		return jobIds(code);
	}

	private List<UUID> jobIds(String code) {
		return jdbc.sql("""
				SELECT j.id FROM analysis_job j JOIN building b ON b.id = j.building_id WHERE b.code = ? ORDER BY j.id
				""").param(code).query(UUID.class).list();
	}

	private Outcome apply(UUID job, String expected) {
		return results.apply(new Completion(job, key(job), writeResult(job, expected)));
	}

	private static String key(UUID job) {
		return "jobs/" + job + "/results.json";
	}

	/** A contract-valid result with the given {@code expected} array; returns its SHA-256. */
	private String writeResult(UUID job, String expected) {
		String extractSha = jdbc.sql("SELECT extract_sha256 FROM analysis_job WHERE id = ?").param(job)
			.query(String.class).single();
		String result = """
				{"schema_version":1,"job_id":"%s","kind":"DETECTION","extract_sha256":"%s","model_version":"fake-analytics",
				 "model":{"type":"TOWT","status":"FITTED","training_hours":1344,"parameters":152,"cv_rmse":0.0636,
				          "nmbe":0.0,"passes_ashrae_g14":true},
				 "low_confidence":false,"expected":%s,"evaluated_days":[],"candidates":[],"skipped_days":[]}
				""".formatted(job, extractSha, expected);
		assertThat(Contracts.validate(Contracts.JSON.readTree(result), "result.schema.json")).isEmpty();
		byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
		s3.putObject(r -> r.bucket(BUCKET).key(key(job)), RequestBody.fromBytes(bytes));
		return ExtractBuilder.sha256(bytes);
	}

	/** Every hour of the local days, expected ± 1 kWh. */
	private static String expectedHours(LocalDate from, LocalDate to, String kwh) {
		BigDecimal e = new BigDecimal(kwh);
		List<String> hours = new ArrayList<>();
		for (Instant h = DublinTime.startOfDay(from); h.isBefore(DublinTime.startOfDay(to.plusDays(1)));
				h = h.plus(Duration.ofHours(1))) {
			hours.add("{\"hour_start_utc\":\"%s\",\"expected_kwh\":%s,\"lower_kwh\":%s,\"upper_kwh\":%s}"
				.formatted(h, e, e.subtract(BigDecimal.ONE), e.add(BigDecimal.ONE)));
		}
		return "[" + String.join(",", hours) + "]";
	}

	/** SyntheticHdf's kW readings as kWh: each half-hour contributes half its value. */
	private static BigDecimal actualKwh(Instant hourStart) {
		return SyntheticHdf.importValue(hourStart).add(SyntheticHdf.importValue(hourStart.plusSeconds(1800)))
			.multiply(new BigDecimal("0.5"));
	}

	private static BigDecimal actualKwh(LocalDate day) {
		BigDecimal sum = BigDecimal.ZERO;
		for (Instant h = DublinTime.startOfDay(day); h.isBefore(DublinTime.startOfDay(day.plusDays(1)));
				h = h.plus(Duration.ofHours(1))) {
			sum = sum.add(actualKwh(h));
		}
		return sum;
	}

	private static JsonNode json(HttpResponse<String> response) {
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return JSON.readTree(response.body());
	}

	private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for analysis jobs");
			}
			Thread.sleep(200);
		}
	}
}
