package io.github.cgsaxto.energyops.ingestion;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The import pipeline end to end against PostgreSQL, Keycloak and S3 (ING-01..10, ADR-0009, -0019, -0020).
 * Each test uses its own meter or day so tests don't depend on each other.
 */
class ImportPipelineIT extends IntegrationTestSupport {

	/** Demo meters (db/demo/R__brightwater_demo.sql). */
	private static final String DUB_1 = "10000000101";

	private static final String DUB_2 = "10000000102";

	private static final String CRK = "10000000201";

	private static final String GWY = "10000000301";

	@Autowired
	ImportService importService;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	private HttpResponse<String> uploadAsIngestionClient(String filename, String content, Map<String, String> fields) {
		return upload("/api/v1/imports", ingestionToken("readings:write"), filename, content, fields);
	}

	private JsonNode batch(String id) {
		return JSON.readTree(get("/api/v1/imports/" + id, userToken("energy.manager")).body());
	}

	private static String hdfDay(String mprn, LocalDate day, boolean withExport) {
		return SyntheticHdf.file(SyntheticHdf.lines(mprn, day, day, "kW", withExport));
	}

	private long readings(String mprn, String sqlCondition, Object... params) {
		return jdbc.sql("SELECT count(*) FROM meter_reading r JOIN meter m ON m.id = r.meter_id WHERE m.mprn = ? AND " + sqlCondition)
			.params(withFirst(mprn, params)).query(Long.class).single();
	}

	private static Object[] withFirst(Object first, Object... rest) {
		Object[] all = new Object[rest.length + 1];
		all[0] = first;
		System.arraycopy(rest, 0, all, 1, rest.length);
		return all;
	}

	@Test
	void uploadedHdfIsQueuedThenAppliedWithExportRowsIgnored() {
		LocalDate day = LocalDate.of(2026, 10, 3);
		HttpResponse<String> response = uploadAsIngestionClient("crk.csv", hdfDay(CRK, day, true), Map.of());

		assertThat(response.statusCode()).isEqualTo(202);
		JsonNode queued = JSON.readTree(response.body());
		assertThat(queued.get("status").asString()).isEqualTo("RECEIVED");
		assertThat(response.headers().firstValue("Location")).hasValue("/api/v1/imports/" + queued.get("id").asString());

		importService.processPending();

		JsonNode done = batch(queued.get("id").asString());
		assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
		assertThat(done.get("format").asString()).isEqualTo("HDF");
		assertThat(done.at("/rows/accepted").asInt()).isEqualTo(48);
		assertThat(done.at("/rows/new").asInt()).isEqualTo(48);
		assertThat(done.at("/rows/ignored_export").asInt()).isEqualTo(48);
		assertThat(readings(CRK, "r.interval_start >= ? AND r.interval_start < ?",
				ts("2026-10-02T23:00:00Z"), ts("2026-10-03T23:00:00Z"))).isEqualTo(48);
	}

	@Test
	void sameFileAgainReturnsTheExistingBatchWith200() {
		String content = hdfDay(CRK, LocalDate.of(2026, 10, 4), false);
		String first = JSON.readTree(uploadAsIngestionClient("a.csv", content, Map.of()).body()).get("id").asString();
		importService.processPending();

		HttpResponse<String> again = uploadAsIngestionClient("renamed.csv", content, Map.of());

		assertThat(again.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(again.body()).get("id").asString()).isEqualTo(first);
	}

	@Test
	void autumnDayCompletesWithFourExemptAmbiguousRejections() {
		String id = JSON.readTree(uploadAsIngestionClient("autumn.csv",
				SyntheticHdf.file(SyntheticHdf.lines(GWY, LocalDate.of(2025, 10, 26), LocalDate.of(2025, 10, 26), "kW", false)),
				Map.of()).body()).get("id").asString();

		importService.processPending();

		JsonNode done = batch(id);
		assertThat(done.get("status").asString()).isEqualTo("COMPLETED_WITH_REJECTIONS");
		assertThat(done.at("/rows/accepted").asInt()).isEqualTo(46);
		assertThat(done.at("/rows/exempt_ambiguous").asInt()).isEqualTo(4);
		assertThat(done.at("/rows/rejected_counted").asInt()).isZero();
		assertThat(done.at("/rejectionsByReason/AMBIGUOUS_LOCAL_TIME").asLong()).isEqualTo(4);
		assertThat(done.get("rejections")).hasSize(4);
	}

	@Test
	void fileAboveTheThresholdFailsCommitsNothingAndIsCopiedToFailedFolder() {
		LocalDate day = LocalDate.of(2026, 9, 1);
		List<String> lines = new ArrayList<>(SyntheticHdf.lines(DUB_1, day, day, "kW", false));
		for (int i = 0; i < 3; i++) {
			lines.set(i, lines.get(i).replaceFirst(",[0-9.]+,", ",abc,")); // 3 / 48 = 6.25 %
		}
		String id = JSON.readTree(uploadAsIngestionClient("broken.csv", SyntheticHdf.file(lines), Map.of()).body())
			.get("id").asString();

		importService.processPending();

		JsonNode done = batch(id);
		assertThat(done.get("status").asString()).isEqualTo("FAILED");
		assertThat(done.get("failureReason").asString()).contains("3 of 48").contains("threshold");
		assertThat(done.at("/rows/accepted").asInt()).isZero();
		assertThat(readings(DUB_1, "r.batch_id = ?", UUID.fromString(id))).isZero();
		assertThat(s3.listObjectsV2(r -> r.bucket(BUCKET).prefix("meter-drop/failed/" + id)).contents()).hasSize(1);
	}

	@Test
	void unregisteredMeterFailsTheFile() {
		String id = JSON.readTree(uploadAsIngestionClient("unknown.csv",
				hdfDay("19999999999", LocalDate.of(2026, 9, 2), false), Map.of()).body()).get("id").asString();

		importService.processPending();

		JsonNode done = batch(id);
		assertThat(done.get("status").asString()).isEqualTo("FAILED");
		assertThat(done.at("/rejectionsByReason/UNKNOWN_MPRN").asLong()).isEqualTo(48);
	}

	@Test
	void revisionsFollowPrecedenceAndReportEachOutcome() {
		String interval = "2026-08-10T09:00Z";
		String estimated = genericFile(DUB_2, interval, "1.0", "ESTIMATED");
		String actual = genericFile(DUB_2, interval, "1.2", "ACTUAL");
		String olderEstimate = genericFile(DUB_2, interval, "0.9", "ESTIMATED");

		uploadAsIngestionClient("e.csv", estimated, Map.of("sourceAsOf", "2026-08-11T05:00:00Z"));
		importService.processPending();
		String revisedId = JSON.readTree(uploadAsIngestionClient("a.csv", actual,
				Map.of("sourceAsOf", "2026-08-12T05:00:00Z")).body()).get("id").asString();
		importService.processPending();
		String supersededId = JSON.readTree(uploadAsIngestionClient("old.csv", olderEstimate,
				Map.of("sourceAsOf", "2026-08-10T23:00:00Z")).body()).get("id").asString();
		importService.processPending();

		assertThat(batch(revisedId).at("/rows/revised").asInt()).isEqualTo(1);
		assertThat(batch(supersededId).at("/rows/superseded_on_arrival").asInt()).isEqualTo(1);
		assertThat(readings(DUB_2, "r.interval_start = ?", ts("2026-08-10T09:00:00Z"))).isEqualTo(3);
		Map<String, Object> current = jdbc.sql("""
				SELECT c.kwh, c.quality FROM meter_reading_current c JOIN meter m ON m.id = c.meter_id
				WHERE m.mprn = ? AND c.interval_start = ?
				""").params(DUB_2, ts("2026-08-10T09:00:00Z")).query().singleRow();
		assertThat((java.math.BigDecimal) current.get("kwh")).isEqualByComparingTo("1.2");
		assertThat(current.get("quality")).isEqualTo("ACTUAL");
	}

	@Test
	void effectiveReadingsAreIdenticalForEveryArrivalOrder() {
		// Three files with distinct source_as_of, including ADR-0020's counterexample (Mon=1, Wed=1, Tue=2)
		// and an estimated/actual mix. Every permutation goes to its own fresh meter.
		record File(String sourceAsOf, String rows) {
		}
		List<File> files = List.of(
				new File("2026-07-06T05:00:00Z", rowsFor("1", "ACTUAL", "3", "ESTIMATED")),   // Mon
				new File("2026-07-08T05:00:00Z", rowsFor("1", "ACTUAL", "2", "ESTIMATED")),   // Wed
				new File("2026-07-07T05:00:00Z", rowsFor("2", "ACTUAL", "4", "ACTUAL")));     // Tue
		int[][] permutations = { { 0, 1, 2 }, { 0, 2, 1 }, { 1, 0, 2 }, { 1, 2, 0 }, { 2, 0, 1 }, { 2, 1, 0 } };
		List<List<Map<String, Object>>> snapshots = new ArrayList<>();
		for (int p = 0; p < permutations.length; p++) {
			String mprn = "1000000090" + p;
			assertThat(postJson("/api/v1/buildings/DUB-01/meters", userToken("energy.manager"),
					"{\"mprn\":\"" + mprn + "\"}").statusCode()).isEqualTo(201);
			for (int index : permutations[p]) {
				File file = files.get(index);
				uploadAsIngestionClient("p" + p + ".csv", "mprn,interval_start,kwh,quality\n"
						+ file.rows().replace("MPRN", mprn), Map.of("sourceAsOf", file.sourceAsOf()));
				importService.processPending();
			}
			snapshots.add(jdbc.sql("""
					SELECT c.interval_start, c.kwh::text AS kwh, c.quality, c.source_as_of
					FROM meter_reading_current c JOIN meter m ON m.id = c.meter_id WHERE m.mprn = ?
					ORDER BY c.interval_start
					""").param(mprn).query().listOfRows());
		}

		assertThat(snapshots).allSatisfy(s -> assertThat(s).isEqualTo(snapshots.getFirst()));
		assertThat(snapshots.getFirst()).extracting(row -> row.get("kwh")).containsExactly("1.000000", "4.000000");
	}

	@Test
	void concurrentWorkersOnTheSameMeterSerialiseThroughAdvisoryLocks() throws Exception {
		String interval = "2026-06-15T10:00Z";
		uploadAsIngestionClient("c1.csv", genericFile(CRK, interval, "5", "ESTIMATED"), Map.of("sourceAsOf", "2026-06-16T00:00:00Z"));
		uploadAsIngestionClient("c2.csv", genericFile(CRK, interval, "6", "ACTUAL"), Map.of("sourceAsOf", "2026-06-17T00:00:00Z"));

		CountDownLatch start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(2)) {
			List<CompletableFuture<ImportService.Step>> workers = List.of(
					CompletableFuture.supplyAsync(() -> awaitThen(start, importService::processNext), pool),
					CompletableFuture.supplyAsync(() -> awaitThen(start, importService::processNext), pool));
			start.countDown();
			assertThat(workers.stream().map(CompletableFuture::join))
				.containsExactly(ImportService.Step.PROCESSED, ImportService.Step.PROCESSED);
		}

		assertThat(jdbc.sql("""
				SELECT r.revision FROM meter_reading r JOIN meter m ON m.id = r.meter_id
				WHERE m.mprn = ? AND r.interval_start = ? ORDER BY r.revision
				""").params(CRK, ts("2026-06-15T10:00:00Z")).query(Integer.class).list()).containsExactly(1, 2);
	}

	@Test
	void dropFolderScanArchivesTheFileAndUsesItsDeliveryTimeAsSourceAsOf() {
		String key = "meter-drop/gwy-" + System.nanoTime() + ".csv";
		s3.putObject(r -> r.bucket(BUCKET).key(key), RequestBody.fromString(hdfDay(GWY, LocalDate.of(2026, 5, 5), true)));
		Instant delivered = s3.headObject(r -> r.bucket(BUCKET).key(key)).lastModified();

		HttpResponse<String> scan = postEmpty("/api/v1/imports/scan", userToken("energy.manager"));
		importService.processPending();

		// Other tests may have left files in the shared bucket; assert on this test's own file only.
		assertThat(JSON.readTree(scan.body()).get("queued").asInt()).isGreaterThanOrEqualTo(1);
		assertThat(s3.listObjectsV2(r -> r.bucket(BUCKET).prefix(key)).contents()).isEmpty();
		Map<String, Object> batch = jdbc.sql("""
				SELECT status, source, source_as_of FROM import_batch WHERE original_filename = ?
				""").param(key.substring("meter-drop/".length())).query().singleRow();
		assertThat(batch.get("status")).isEqualTo("COMPLETED");
		assertThat(batch.get("source")).isEqualTo("SCHEDULED");
		// HEAD returns whole seconds, LIST (used by the scan) milliseconds.
		assertThat(((java.sql.Timestamp) batch.get("source_as_of")).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
			.isEqualTo(delivered);
	}

	@Test
	void batchThatKeepsFailingIsMarkedFailedAfterMaxAttempts() {
		String id = JSON.readTree(uploadAsIngestionClient("poison.csv", hdfDay(CRK, LocalDate.of(2026, 4, 1), false),
				Map.of()).body()).get("id").asString();
		String archived = jdbc.sql("SELECT s3_key FROM import_batch WHERE id = ?").param(UUID.fromString(id))
			.query(String.class).single();
		s3.deleteObject(r -> r.bucket(BUCKET).key(archived)); // every attempt now throws

		List<ImportService.Step> steps = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			steps.add(importService.processNext());
		}

		assertThat(steps).containsExactly(ImportService.Step.ATTEMPT_FAILED, ImportService.Step.ATTEMPT_FAILED,
				ImportService.Step.ATTEMPT_FAILED, ImportService.Step.PROCESSED);
		JsonNode done = batch(id);
		assertThat(done.get("status").asString()).isEqualTo("FAILED");
		assertThat(done.get("attempts").asInt()).isEqualTo(4);
		assertThat(done.get("failureReason").asString()).contains("failed 3 times");
	}

	@Test
	void readingsAreAppendOnlyForTheApplicationRole() {
		assertThatThrownBy(() -> jdbc.sql("UPDATE meter_reading SET kwh = 0").update())
			.rootCause().hasMessageContaining("permission denied for table meter_reading");
		assertThatThrownBy(() -> jdbc.sql("DELETE FROM meter_reading").update())
			.rootCause().hasMessageContaining("permission denied for table meter_reading");
	}

	@Test
	void onlyUploadersMayUpload() {
		String content = hdfDay(CRK, LocalDate.of(2026, 3, 3), false);

		assertThat(upload("/api/v1/imports", userToken("fm.cork"), "x.csv", content, Map.of()).statusCode()).isEqualTo(403);
		assertThat(upload("/api/v1/imports", ingestionToken(null), "x.csv", content, Map.of()).statusCode()).isEqualTo(403);
		assertThat(upload("/api/v1/imports", userToken("energy.manager"), "x.csv", content, Map.of()).statusCode()).isEqualTo(202);
		importService.processPending();
	}

	private static String genericFile(String mprn, String intervalStart, String kwh, String quality) {
		return "mprn,interval_start,kwh,quality\n" + mprn + "," + intervalStart + "," + kwh + "," + quality + "\n";
	}

	private static String rowsFor(String kwhA, String qualityA, String kwhB, String qualityB) {
		return "MPRN,2026-07-01T09:00Z," + kwhA + "," + qualityA + "\nMPRN,2026-07-01T09:30Z," + kwhB + "," + qualityB + "\n";
	}

	private static java.time.OffsetDateTime ts(String instant) {
		return Instant.parse(instant).atOffset(java.time.ZoneOffset.UTC);
	}

	private static <T> T awaitThen(CountDownLatch latch, java.util.function.Supplier<T> action) {
		try {
			latch.await();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
		return action.get();
	}
}
