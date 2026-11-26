package io.github.cgsaxto.energyops.analysis.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.internal.AnalysisResultService.Completion;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Planned activities (BLD-06) and training exclusions (ANA-05) as they reach the extract, the consumption API and
 * the audit, through real imports, results, cases and API calls.
 */
class TrainingExclusionIT extends IntegrationTestSupport {

	static final LocalDate SAT = LocalDate.of(2026, 10, 3);

	static final LocalDate SUN = LocalDate.of(2026, 10, 4);

	@Autowired
	ExtractBuilder extracts;

	@Autowired
	BuildingDirectory buildings;

	@Autowired
	AnalysisResultService results;

	@Autowired
	ImportService imports;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	@Test
	void plannedActivityHoursAreOccupiedPlannedAndKeptOutOfTraining() {
		UUID building = building("PLA-01", "10000001050", "fm.cork");

		HttpResponse<String> added = postJson("/api/v1/buildings/PLA-01/planned-activities", userToken("fm.cork"), """
				{"startsAt":"2026-10-03T10:00:00+01:00","endsAt":"2026-10-03T16:00:00+01:00","note":"Open day"}
				""");
		assertThat(added.statusCode()).as(added.body()).isEqualTo(201);

		Map<Integer, String[]> saturday = extractByLocalHour(building, SAT);
		for (int hour = 0; hour < 24; hour++) {
			boolean inside = hour >= 10 && hour < 16;
			String[] row = saturday.get(hour);
			assertThat(row[COLUMNS.indexOf("planned_activity")]).as("planned at " + hour).isEqualTo(String.valueOf(inside));
			assertThat(row[COLUMNS.indexOf("occupied")]).as("occupied at " + hour).isEqualTo(String.valueOf(inside));
			assertThat(row[COLUMNS.indexOf("excluded")]).as("excluded at " + hour).isEqualTo(String.valueOf(inside));
		}

		JsonNode hours = JSON.readTree(get("/api/v1/buildings/PLA-01/consumption?from=2026-10-03&to=2026-10-03"
				+ "&granularity=hour", userToken("fm.cork")).body()).get("points");
		assertThat(hours.valueStream().filter(h -> h.get("plannedActivity").asBoolean()).map(h -> h.get("localHour")
			.asInt())).containsExactly(10, 11, 12, 13, 14, 15);
	}

	@Test
	void plannedActivitiesAreScopedValidatedAndAudited() throws Exception {
		building("PLB-01", "10000001051", "fm.cork");
		String path = "/api/v1/buildings/PLB-01/planned-activities";
		String body = """
				{"startsAt":"2026-10-10T09:00:00Z","endsAt":"2026-10-10T17:00:00Z","note":"Fit-out"}
				""";

		assertThat(postJson(path, userToken("fm.dublin"), body).statusCode()).isEqualTo(403); // not their building
		assertThat(postJson(path, userToken("viewer"), body).statusCode()).isEqualTo(403);
		assertThat(postJson(path, userToken("fm.cork"), """
				{"startsAt":"2026-10-10T17:00:00Z","endsAt":"2026-10-10T09:00:00Z","note":"Backwards"}
				""").statusCode()).isEqualTo(400);
		assertThat(postJson(path, userToken("fm.cork"), """
				{"startsAt":"2026-10-01T00:00:00Z","endsAt":"2026-10-20T00:00:00Z","note":"Too long"}
				""").statusCode()).isEqualTo(400);
		assertThat(postJson(path, userToken("fm.cork"), """
				{"startsAt":"2026-10-10T09:00:00Z","endsAt":"2026-10-10T17:00:00Z","note":" "}
				""").statusCode()).isEqualTo(400);

		HttpResponse<String> added = postJson(path, userToken("fm.cork"), body);
		assertThat(added.statusCode()).isEqualTo(201);
		String id = JSON.readTree(added.body()).get("id").asString();
		assertThat(get(path + "?from=2026-10-10T00:00:00Z&to=2026-10-11T00:00:00Z", userToken("viewer")).body())
			.contains(id);
		assertThat(delete(path + "/" + id, userToken("fm.cork"))).isEqualTo(204);
		assertThat(delete(path + "/" + id, userToken("fm.cork"))).isEqualTo(404);

		await(() -> audit("PLB-01").contains("PLANNED_ACTIVITY_REMOVED"), "audit of the removal");
		assertThat(audit("PLB-01")).containsSubsequence("PLANNED_ACTIVITY_REMOVED", "PLANNED_ACTIVITY_ADDED");
	}

	@Test
	void aBaseloadCreepsWeeksAreNeverKeptOutOfTraining() throws Exception {
		// docs/analytics.md §3: a creep spans weeks; excluding it would empty the weekend detector's training window.
		UUID building = building("PLE-01", "10000001054", "fm.cork");
		UUID job = weekendJob("PLE-01", "10000001054");
		jdbc.sql("""
				INSERT INTO anomaly_candidate (id, job_id, building_id, type, first_day, last_day, actual_kwh,
				                               expected_kwh, excess_kwh, score)
				VALUES (?, ?, ?, 'AFTER_HOURS_BASELOAD_CREEP', '2026-08-10', '2026-10-04', 420, 336, 84, 0.25)
				""").params(UUID.randomUUID(), job, building).update();

		assertThat(excludedDays(building)).isEmpty();
	}

	@Test
	void aCandidatesDaysAreKeptOutOfTrainingUntilItsCaseIsDismissedAsAFalsePositive() throws Exception {
		UUID building = building("PLC-01", "10000001052", "fm.cork");
		UUID job = weekendJob("PLC-01", "10000001052");
		results.apply(new Completion(job, key(job), writeResultWithCandidate(job)));
		await(() -> !cases(building).isEmpty(), "a case from the candidate");

		assertThat(excludedDays(building)).containsExactly(SAT, SUN); // 2-5 Oct extracted

		String reference = cases(building).getFirst();
		String etag = get("/api/v1/cases/" + reference, userToken("fm.cork")).headers().firstValue("ETag").orElseThrow();
		HttpResponse<String> dismissed = send(HttpRequest.newBuilder(URI.create(url("/api/v1/cases/" + reference
				+ "/dismiss"))).header("Authorization", "Bearer " + userToken("fm.cork"))
			.header("Content-Type", "application/json").header("If-Match", etag)
			.POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"FALSE_POSITIVE\",\"note\":\"Normal weekend\"}"))
			.build());
		assertThat(dismissed.statusCode()).as(dismissed.body()).isEqualTo(200);

		assertThat(jdbc.sql("SELECT label FROM anomaly_candidate WHERE building_id = ?").param(building)
			.query(String.class).single()).isEqualTo("FALSE_POSITIVE");
		assertThat(excludedDays(building)).isEmpty(); // back in training
	}

	@Test
	void otherDismissalReasonsKeepTheDaysOutOfTraining() throws Exception {
		UUID building = building("PLD-01", "10000001053", "fm.cork");
		UUID job = weekendJob("PLD-01", "10000001053");
		results.apply(new Completion(job, key(job), writeResultWithCandidate(job)));
		UUID candidate = jdbc.sql("SELECT id FROM anomaly_candidate WHERE building_id = ?").param(building)
			.query(UUID.class).single();

		new TrainingExclusions(jdbc, java.util.Optional.empty()).label(List.of(candidate), "EXPECTED_ACTIVITY");

		assertThat(excludedDays(building)).containsExactly(SAT, SUN);
	}

	// --- Extract ------------------------------------------------------------------------------------

	static final List<String> COLUMNS = ExtractBuilder.COLUMNS;

	private List<String[]> extract(UUID building, LocalDate from, LocalDate to) {
		byte[] gzip = extracts.build(buildings.building(building).orElseThrow(), from, to).gzip();
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
			String[] lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n");
			List<String[]> rows = new ArrayList<>();
			for (int i = 1; i < lines.length; i++) {
				rows.add(lines[i].split(",", -1));
			}
			return rows;
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private Map<Integer, String[]> extractByLocalHour(UUID building, LocalDate day) {
		Map<Integer, String[]> byHour = new java.util.HashMap<>();
		for (String[] row : extract(building, day, day)) {
			LocalDateTime local = LocalDateTime.ofInstant(java.time.Instant.parse(row[0]), DublinTime.ZONE);
			byHour.put(local.getHour(), row);
		}
		return byHour;
	}

	/** Days of 2-5 Oct whose every hour is excluded; asserts no day is partly excluded. */
	private List<LocalDate> excludedDays(UUID building) {
		Map<LocalDate, List<Boolean>> byDay = new java.util.TreeMap<>();
		for (String[] row : extract(building, LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 5))) {
			byDay.computeIfAbsent(LocalDate.parse(row[COLUMNS.indexOf("local_date")]), d -> new ArrayList<>())
				.add(Boolean.parseBoolean(row[COLUMNS.indexOf("excluded")]));
		}
		List<LocalDate> excluded = new ArrayList<>();
		byDay.forEach((day, flags) -> {
			assertThat(flags).as(day.toString()).containsOnly(flags.getFirst());
			if (flags.getFirst()) {
				excluded.add(day);
			}
		});
		return excluded;
	}

	// --- Fixtures -----------------------------------------------------------------------------------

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

	/** Imports Saturday and Sunday in one file: one job evaluating both days. */
	private UUID weekendJob(String code, String mprn) throws InterruptedException {
		upload("/api/v1/imports", ingestionToken("readings:write"), code + ".csv",
				SyntheticHdf.file(SyntheticHdf.lines(mprn, SAT, SUN, "kW", false)), Map.of());
		imports.processPending();
		await(() -> !jobs(code).isEmpty(), "a job for " + code);
		return jobs(code).getFirst();
	}

	private List<UUID> jobs(String code) {
		return jdbc.sql("SELECT j.id FROM analysis_job j JOIN building b ON b.id = j.building_id WHERE b.code = ?")
			.param(code).query(UUID.class).list();
	}

	private List<String> cases(UUID building) {
		return jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building).query(String.class)
			.list();
	}

	private static String key(UUID job) {
		return "jobs/" + job + "/results.json";
	}

	private String writeResultWithCandidate(UUID job) {
		String sha = jdbc.sql("SELECT extract_sha256 FROM analysis_job WHERE id = ?").param(job).query(String.class)
			.single();
		String result = """
				{"schema_version":1,"job_id":"%s","kind":"DETECTION","extract_sha256":"%s","model_version":"fake-analytics",
				 "model":{"type":"TOWT","status":"FITTED","training_hours":1344,"parameters":152,"cv_rmse":0.0636,
				          "nmbe":0.0,"passes_ashrae_g14":true},
				 "low_confidence":false,"expected":[],"evaluated_days":[],"skipped_days":[],
				 "candidates":[{"type":"NON_WORKING_DAY_HIGH_USAGE","first_day":"2026-10-03","last_day":"2026-10-04",
				   "actual_kwh":460.422,"expected_kwh":125.073,"excess_kwh":335.349,"score":2.6812,
				   "days":[{"date":"2026-10-03","actual_kwh":252.981,"expected_kwh":65.644,"excess_kwh":187.337,
				            "hours_above_upper":12,"complete_share":1.0,"flagged":true}],"unassessed_days":[]}]}
				""".formatted(job, sha);
		assertThat(Contracts.validate(Contracts.JSON.readTree(result), "result.schema.json")).isEmpty();
		byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
		s3.putObject(r -> r.bucket(BUCKET).key(key(job)), RequestBody.fromBytes(bytes));
		return ExtractBuilder.sha256(bytes);
	}

	private List<String> audit(String building) {
		return JSON.readTree(get("/api/v1/audit?building=" + building, userToken("energy.manager")).body()).get("items")
			.valueStream().map(e -> e.get("action").asString()).toList();
	}

	private int delete(String path, String token) {
		return send(HttpRequest.newBuilder(URI.create(url(path))).header("Authorization", "Bearer " + token).DELETE()
			.build()).statusCode();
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
