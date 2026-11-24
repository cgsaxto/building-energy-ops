package io.github.cgsaxto.energyops.analysis.internal;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.IncompleteEventPublications;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The job pipeline against real SQS and S3 emulators, with a fake analytics service standing in for Python
 * (the real worker's algorithm is tested in the analytics suite; both meet end to end in Phase 3c). Every
 * failure scenario of ADR-0005 and ADR-0017 that lives on the core-api side is here. Each test uses its own
 * building, so jobs and messages can be told apart on the shared queues.
 */
class AnalysisPipelineIT extends IntegrationTestSupport {

	/** Test-only crash points; production uses AnalysisFaults.NONE. */
	static final class Faults implements AnalysisFaults {

		final AtomicInteger failBeforeSend = new AtomicInteger();

		final AtomicInteger failAfterSend = new AtomicInteger();

		final AtomicInteger failAfterCommit = new AtomicInteger();

		final AtomicInteger afterCommitCalls = new AtomicInteger();

		@Override
		public void beforeRequestSend(UUID jobId) {
			if (failBeforeSend.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
				throw new IllegalStateException("simulated: SQS unavailable");
			}
		}

		@Override
		public void afterRequestSend(UUID jobId) {
			if (failAfterSend.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
				throw new IllegalStateException("simulated: crash after send");
			}
		}

		@Override
		public void afterResultCommitted(UUID jobId) {
			afterCommitCalls.incrementAndGet();
			if (failAfterCommit.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
				throw new IllegalStateException("simulated: crash after commit, before acknowledging");
			}
		}
	}

	static final Faults FAULTS = new Faults();

	static final List<Object> EVENTS = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		AnalysisFaults analysisFaults() {
			return FAULTS;
		}

		@Bean
		Object eventRecorder() {
			return new Object() {
				@EventListener
				void anomaly(AnomalyDetected event) {
					EVENTS.add(event);
				}

				@EventListener
				void failed(AnalysisJobFailed event) {
					EVENTS.add(event);
				}
			};
		}
	}

	@Autowired
	ImportService imports;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	@Autowired
	SqsAsyncClient sqs;

	@Autowired
	IncompleteEventPublications incomplete;

	@Autowired
	AnalysisWatchdog watchdog;

	// --- Scenarios ----------------------------------------------------------------------------------

	@Test
	void requestIsRelayedAndAResultIsAppliedWithItsCandidate() throws Exception {
		UUID job = newWeekendJob("APA-01", "10000000961");

		List<Message> requests = awaitRequests(job, 1);
		JsonNode request = Contracts.JSON.readTree(requests.getFirst().body());
		assertThat(Contracts.validate(request, "requested.schema.json")).isEmpty();
		completeLikeAnalytics(job, true);

		await(() -> "COMPLETED".equals(status(job)), "job completed");
		assertThat(candidates(job)).hasSize(1);
		assertThat(anomalies(job)).singleElement().satisfies(a -> {
			assertThat(a.firstDay()).isEqualTo(LocalDate.of(2026, 10, 3));
			assertThat(a.excessKwh()).isEqualByComparingTo("335.349");
		});
		Map<String, Object> row = jdbc.sql("SELECT model_version, model_status, low_confidence FROM analysis_job WHERE id = ?")
			.param(job).query().singleRow();
		assertThat(row).containsEntry("model_version", "fake-analytics").containsEntry("model_status", "FITTED")
			.containsEntry("low_confidence", false);
	}

	/** 24-26 Oct 2026 (bank holiday Monday) with the clock change's 25 Oct unjudged, as analytics reports it. */
	private static String spanningTheClockChange(String unassessed) {
		return """
				{"type":"NON_WORKING_DAY_HIGH_USAGE","first_day":"2026-10-24","last_day":"2026-10-26",
				 "actual_kwh":469.367,"expected_kwh":120.548,"excess_kwh":348.819,"score":2.8936,
				 "days":[{"date":"2026-10-24","actual_kwh":243.189,"expected_kwh":60.303,"excess_kwh":182.886,
				          "hours_above_upper":12,"complete_share":1.0,"flagged":true},
				         {"date":"2026-10-26","actual_kwh":226.178,"expected_kwh":60.245,"excess_kwh":165.933,
				          "hours_above_upper":11,"complete_share":1.0,"flagged":true}],
				 "unassessed_days":["%s"]}""".formatted(unassessed);
	}

	@Test
	void aSpanKeepsTheDayThatCouldntBeJudgedApartFromItsEvidence() throws Exception {
		UUID job = newWeekendJob("APK-01", "10000000971", LocalDate.of(2026, 10, 26));
		awaitRequests(job, 1);

		sendCompletion(job, writeResult(job, spanningTheClockChange("2026-10-25"), null));

		await(() -> "COMPLETED".equals(status(job)), "job completed");
		assertThat(candidates(job)).singleElement().satisfies(c -> assertThat(c.get("unassessed_days").toString())
			.isEqualTo("{2026-10-25}"));
		assertThat(anomalies(job)).singleElement().satisfies(a -> {
			assertThat(a.firstDay()).isEqualTo(LocalDate.of(2026, 10, 24));
			assertThat(a.lastDay()).isEqualTo(LocalDate.of(2026, 10, 26));
			assertThat(a.unassessedDays()).containsExactly(LocalDate.of(2026, 10, 25));
			assertThat(a.evidenceDays()).containsExactly(LocalDate.of(2026, 10, 24), LocalDate.of(2026, 10, 26));
		});
	}

	@Test
	void anUnassessedDayThatIsAlsoEvidenceOrOutsideTheSpanIsRejected() throws Exception {
		UUID job = newWeekendJob("APL-01", "10000000972", LocalDate.of(2026, 10, 26));
		awaitRequests(job, 1);

		sendCompletion(job, writeResult(job, spanningTheClockChange("2026-10-24"), null)); // also an evidence day

		Thread.sleep(4000);
		assertThat(status(job)).isEqualTo("QUEUED");
		assertThat(appliedCount(job)).isZero();
		assertThat(candidates(job)).isEmpty();
	}

	@Test
	void duplicateCompletionMessagesAreAppliedOnce() throws Exception {
		UUID job = newWeekendJob("APB-01", "10000000962");
		awaitRequests(job, 1);

		completeLikeAnalytics(job, true);
		sendCompletion(job, resultSha(job)); // the same completion again (ADR-0005: worker crashed before deleting)

		await(() -> "COMPLETED".equals(status(job)), "job completed");
		Thread.sleep(3000); // give the duplicate time to be processed
		assertThat(appliedCount(job)).isEqualTo(1);
		assertThat(candidates(job)).hasSize(1);
		assertThat(anomalies(job)).hasSize(1);
	}

	@Test
	void crashAfterCommitBeforeAcknowledgingIsRedeliveredWithoutDoubleApplication() throws Exception {
		UUID job = newWeekendJob("APC-01", "10000000963");
		awaitRequests(job, 1);
		int callsBefore = FAULTS.afterCommitCalls.get();
		FAULTS.failAfterCommit.set(1);

		completeLikeAnalytics(job, true);

		await(() -> FAULTS.afterCommitCalls.get() >= callsBefore + 2, "message redelivered after the simulated crash");
		assertThat(status(job)).isEqualTo("COMPLETED");
		assertThat(appliedCount(job)).isEqualTo(1);
		assertThat(anomalies(job)).hasSize(1);
	}

	@Test
	void sqsUnavailableLeavesThePublicationIncompleteAndResubmissionDeliversOnce() throws Exception {
		FAULTS.failBeforeSend.set(1);
		UUID job = newWeekendJob("APD-01", "10000000964");

		Thread.sleep(2000);
		assertThat(status(job)).isEqualTo("QUEUED"); // the business transaction was not rolled back
		assertThat(receiveFor(job, Duration.ofSeconds(2))).isEmpty();

		incomplete.resubmitIncompletePublications(publication -> true);

		assertThat(awaitRequests(job, 1)).hasSize(1);
		assertThat(receiveFor(job, Duration.ofSeconds(3))).isEmpty(); // exactly once
	}

	@Test
	void crashAfterSendGivesADuplicateRequestButASingleEffect() throws Exception {
		FAULTS.failAfterSend.set(1);
		UUID job = newWeekendJob("APE-01", "10000000965");
		awaitRequests(job, 1); // sent, but the publication wasn't marked complete

		incomplete.resubmitIncompletePublications(publication -> true);
		awaitRequests(job, 1); // the duplicate request

		completeLikeAnalytics(job, true); // the worker answers each request
		completeLikeAnalytics(job, true);

		await(() -> "COMPLETED".equals(status(job)), "job completed");
		Thread.sleep(3000);
		assertThat(appliedCount(job)).isEqualTo(1);
		assertThat(anomalies(job)).hasSize(1);
	}

	@Test
	void tamperedResultIsNeverAppliedAndEndsInTheDeadLetterQueue() throws Exception {
		UUID job = newWeekendJob("APF-01", "10000000966");
		awaitRequests(job, 1);
		writeResult(job, true, null);

		sendCompletion(job, "0".repeat(64)); // hash doesn't match the stored result

		String dlq = queueUrl("analysis-results-dlq");
		List<Message> parked = new ArrayList<>();
		await(() -> {
			parked.addAll(sqs.receiveMessage(r -> r.queueUrl(dlq).maxNumberOfMessages(10).waitTimeSeconds(1)).join()
				.messages().stream().filter(m -> m.body().contains(job.toString())).toList());
			return !parked.isEmpty();
		}, "completion parked in the DLQ after its maximum receives");
		assertThat(status(job)).isEqualTo("QUEUED");
		assertThat(appliedCount(job)).isZero();
	}

	@Test
	void resultFromADifferentExtractIsRejected() throws Exception {
		UUID job = newWeekendJob("APG-01", "10000000967");
		awaitRequests(job, 1);
		String sha = writeResult(job, true, "f".repeat(64)); // computed from another extract

		sendCompletion(job, sha);

		Thread.sleep(4000);
		assertThat(status(job)).isEqualTo("QUEUED");
		assertThat(appliedCount(job)).isZero();
	}

	@Test
	void resultThatIsNotStrictJsonIsRejected() throws Exception {
		UUID job = newWeekendJob("APJ-01", "10000000970");
		awaitRequests(job, 1);
		// What the analytics worker wrote before it switched to strict JSON: NaN prediction bands.
		String sha = writeResult(job, false, null);
		byte[] withNan = new String(object("jobs/" + job + "/results.json"), StandardCharsets.UTF_8)
			.replace("\"expected\":[]",
					"\"expected\":[{\"hour_start_utc\":\"2026-10-03T00:00:00Z\",\"expected_kwh\":1.0,"
							+ "\"lower_kwh\":NaN,\"upper_kwh\":NaN}]")
			.getBytes(StandardCharsets.UTF_8);
		assertThat(ExtractBuilder.sha256(withNan)).isNotEqualTo(sha);
		s3.putObject(r -> r.bucket(BUCKET).key("jobs/" + job + "/results.json"), RequestBody.fromBytes(withNan));

		sendCompletion(job, ExtractBuilder.sha256(withNan)); // hash matches: only the parse can reject it

		Thread.sleep(4000);
		assertThat(status(job)).isEqualTo("QUEUED"); // left for the watchdog to request again
		assertThat(appliedCount(job)).isZero();
	}

	@Test
	void watchdogRequestsAStuckJobAgainThenGivesUp() throws Exception {
		UUID job = newWeekendJob("APH-01", "10000000968");
		awaitRequests(job, 1);
		Instant later = Instant.now();

		for (int attempt = 2; attempt <= 3; attempt++) {
			later = later.plus(Duration.ofMinutes(61));
			watchdog.check(later);
			assertThat(attempts(job)).isEqualTo(attempt);
			assertThat(awaitRequests(job, 1)).hasSize(1); // requested again, same job id
		}
		// The last round through the scheduled entry point, with the injected (proxied) watchdog as in production:
		// it read the proxy's uninitialised clock field and failed with a NullPointerException, found end to end.
		new AnalysisWatchdog.Schedule(watchdog, Optional.of(Clock.fixed(later.plus(Duration.ofMinutes(61)),
				ZoneOffset.UTC))).run();

		assertThat(status(job)).isEqualTo("FAILED");
		assertThat(EVENTS).anySatisfy(e -> assertThat(e).isInstanceOfSatisfying(AnalysisJobFailed.class,
				f -> assertThat(f.jobId()).isEqualTo(job)));
	}

	@Autowired
	AnalysisResultService results;

	@Test
	void twoConsumersApplyingTheSameResultConcurrentlyApplyItOnce() throws Exception {
		// Both may see the job still QUEUED; applied_job_result decides which one applies (ADR-0005).
		UUID job = newWeekendJob("API-01", "10000000969");
		awaitRequests(job, 1);
		String sha = writeResult(job, true, null);
		var completion = new AnalysisResultService.Completion(job, "jobs/" + job + "/results.json", sha);
		var start = new java.util.concurrent.CountDownLatch(1);

		List<AnalysisResultService.Outcome> outcomes;
		try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> { start.await(); return results.apply(completion); });
			var b = pool.submit(() -> { start.await(); return results.apply(completion); });
			start.countDown();
			outcomes = List.of(a.get(), b.get());
		}

		assertThat(outcomes).containsOnlyOnce(AnalysisResultService.Outcome.APPLIED);
		assertThat(appliedCount(job)).isEqualTo(1);
		assertThat(anomalies(job)).hasSize(1);
	}

	// --- Fake analytics: what the Python worker does, minus the maths -----------------------------------

	private void completeLikeAnalytics(UUID job, boolean withCandidate) {
		sendCompletion(job, writeResult(job, withCandidate, null));
	}

	/** Writes a contract-valid results.json; returns its SHA-256. */
	private String writeResult(UUID job, boolean withCandidate, String extractShaOverride) {
		String candidates = !withCandidate ? "" : """
				{"type":"NON_WORKING_DAY_HIGH_USAGE","first_day":"2026-10-03","last_day":"2026-10-04",
				 "actual_kwh":460.422,"expected_kwh":125.073,"excess_kwh":335.349,"score":2.6812,
				 "days":[{"date":"2026-10-03","actual_kwh":252.981,"expected_kwh":65.644,"excess_kwh":187.337,
				          "hours_above_upper":12,"complete_share":1.0,"flagged":true}],"unassessed_days":[]}""";
		return writeResult(job, candidates, extractShaOverride);
	}

	private String writeResult(UUID job, String candidates, String extractShaOverride) {
		JsonNode manifest = Contracts.JSON.readTree(object("jobs/" + job + "/manifest.json"));
		String result = """
				{"schema_version":1,"job_id":"%s","kind":"DETECTION","extract_sha256":"%s","model_version":"fake-analytics",
				 "model":{"type":"TOWT","status":"FITTED","training_hours":1344,"parameters":152,"cv_rmse":0.0636,
				          "nmbe":0.0,"passes_ashrae_g14":true},
				 "low_confidence":false,"expected":[],"evaluated_days":[],"candidates":[%s],"skipped_days":[]}
				""".formatted(job, extractShaOverride != null ? extractShaOverride : manifest.at("/extract/sha256").asString(),
				candidates);
		assertThat(Contracts.validate(Contracts.JSON.readTree(result), "result.schema.json")).isEmpty();
		byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
		s3.putObject(r -> r.bucket(BUCKET).key("jobs/" + job + "/results.json"), RequestBody.fromBytes(bytes));
		return ExtractBuilder.sha256(bytes);
	}

	private String resultSha(UUID job) {
		return ExtractBuilder.sha256(object("jobs/" + job + "/results.json"));
	}

	private void sendCompletion(UUID job, String sha) {
		String body = "{\"job_id\":\"%s\",\"result_key\":\"jobs/%s/results.json\",\"result_sha256\":\"%s\"}"
			.formatted(job, job, sha);
		sqs.sendMessage(r -> r.queueUrl(queueUrl("analysis-results")).messageBody(body)).join();
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private UUID newWeekendJob(String code, String mprn) throws Exception {
		return newWeekendJob(code, mprn, LocalDate.of(2026, 10, 4));
	}

	/** A detection job for the run of non-working days up to {@code day}, whose file is imported. */
	private UUID newWeekendJob(String code, String mprn, LocalDate day) throws Exception {
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", userToken("energy.manager"), "{\"mprn\":\"" + mprn + "\"}");
		upload("/api/v1/imports", ingestionToken("readings:write"), code + ".csv",
				SyntheticHdf.file(SyntheticHdf.lines(mprn, day, day, "kW", false)), Map.of());
		imports.processPending();
		await(() -> !jobIds(code).isEmpty(), "job for " + code);
		return jobIds(code).getFirst();
	}

	private List<UUID> jobIds(String code) {
		return jdbc.sql("SELECT j.id FROM analysis_job j JOIN building b ON b.id = j.building_id WHERE b.code = ?")
			.param(code).query(UUID.class).list();
	}

	/** Receives (and deletes) request messages for this job until {@code count} arrived. */
	private List<Message> awaitRequests(UUID job, int count) throws InterruptedException {
		List<Message> found = new ArrayList<>();
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (found.size() < count && System.nanoTime() < deadline) {
			found.addAll(receiveFor(job, Duration.ofSeconds(1)));
		}
		assertThat(found).as("requests for " + job).hasSizeGreaterThanOrEqualTo(count);
		return found;
	}

	private List<Message> receiveFor(UUID job, Duration wait) {
		String url = queueUrl("analysis-requests");
		List<Message> mine = new ArrayList<>();
		long deadline = System.nanoTime() + wait.toNanos();
		while (System.nanoTime() < deadline) {
			for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)
				.visibilityTimeout(1)).join().messages()) {
				if (m.body().contains(job.toString())) {
					sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(m.receiptHandle())).join();
					mine.add(m);
				}
			}
			if (!mine.isEmpty()) {
				break;
			}
		}
		return mine;
	}

	private String queueUrl(String name) {
		return sqs.getQueueUrl(r -> r.queueName(name)).join().queueUrl();
	}

	private byte[] object(String key) {
		return s3.getObjectAsBytes(r -> r.bucket(BUCKET).key(key)).asByteArray();
	}

	private String status(UUID job) {
		return jdbc.sql("SELECT status FROM analysis_job WHERE id = ?").param(job).query(String.class).single();
	}

	private int attempts(UUID job) {
		return jdbc.sql("SELECT attempts FROM analysis_job WHERE id = ?").param(job).query(Integer.class).single();
	}

	private long appliedCount(UUID job) {
		return jdbc.sql("SELECT count(*) FROM applied_job_result WHERE job_id = ?").param(job).query(Long.class).single();
	}

	private List<Map<String, Object>> candidates(UUID job) {
		return jdbc.sql("SELECT * FROM anomaly_candidate WHERE job_id = ?").param(job).query().listOfRows();
	}

	private List<AnomalyDetected> anomalies(UUID job) {
		return EVENTS.stream().filter(AnomalyDetected.class::isInstance).map(AnomalyDetected.class::cast)
			.filter(a -> a.jobId().equals(job)).toList();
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
