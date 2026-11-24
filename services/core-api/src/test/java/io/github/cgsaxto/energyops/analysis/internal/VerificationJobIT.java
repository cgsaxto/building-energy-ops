package io.github.cgsaxto.energyops.analysis.internal;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsAsyncClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.analysis.VerificationJobs;
import io.github.cgsaxto.energyops.analysis.internal.AnalysisResultService.Completion;
import io.github.cgsaxto.energyops.analysis.internal.AnalysisResultService.Outcome;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** Verification jobs through the shared pipeline: contract-checked manifest, SQS kind, result, watchdog. */
class VerificationJobIT extends IntegrationTestSupport {

	static final List<VerificationAnalysed> ANALYSED = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		Object verificationRecorder() {
			return new Object() {
				@EventListener
				void analysed(VerificationAnalysed e) {
					ANALYSED.add(e);
				}
			};
		}
	}

	@Autowired
	VerificationJobs jobs;

	@Autowired
	AnalysisResultService results;

	@Autowired
	AnalysisWatchdog watchdog;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	@Autowired
	SqsAsyncClient sqs;

	@Test
	void aVerificationJobGetsAContractCheckedManifestAndAnExtractOverAllThreePeriods() throws Exception {
		UUID job = request("VJA-01");

		JsonNode manifest = Contracts.JSON.readTree(object("jobs/" + job + "/manifest.json"));
		assertThat(Contracts.validate(manifest, "verification-manifest.schema.json")).isEmpty();
		assertThat(manifest.get("fault").get("to").asString()).isEqualTo("2026-10-08");
		assertThat(manifest.get("parameters").get("seed").asLong()).isEqualTo(42);
		assertThat(manifest.get("parameters").get("temperature_term_min_fault_days").asInt()).isEqualTo(8);
		assertThat(manifest.get("parameters").get("abs_threshold_kwh").decimalValue()).isEqualByComparingTo("10");
		assertThat(manifest.get("parameters").get("ci_scale").decimalValue()).isEqualByComparingTo("2.099");
		var row = jdbc.sql("SELECT kind, training_from, evaluation_to, extract_rows FROM analysis_job WHERE id = ?")
			.param(job).query().singleRow();
		assertThat(row.get("kind")).isEqualTo("VERIFICATION");
		// 8 Aug to 22 Oct, local days, with no clock change in between: 76 days of 24 hours.
		assertThat(row.get("extract_rows")).isEqualTo(76 * 24);

		JsonNode message = awaitRequest(job);
		assertThat(message.get("kind").asString()).isEqualTo("VERIFICATION");
		assertThat(Contracts.validate(message, "requested.schema.json")).isEmpty();
	}

	@Test
	void aVerificationResultIsAppliedOnceAndAnnounced() throws Exception {
		UUID job = request("VJB-01");
		String sha = writeResult(job, verificationResult(job));

		assertThat(results.apply(new Completion(job, key(job), sha))).isEqualTo(Outcome.APPLIED);
		assertThat(results.apply(new Completion(job, key(job), sha))).isEqualTo(Outcome.NOT_QUEUED);

		assertThat(jdbc.sql("SELECT status FROM analysis_job WHERE id = ?").param(job).query(String.class).single())
			.isEqualTo("COMPLETED");
		assertThat(ANALYSED.stream().filter(e -> e.jobId().equals(job))).singleElement().satisfies(e -> {
			assertThat(e.recoveryOutcome()).isEqualTo("RECOVERED");
			assertThat(e.savings().status()).isEqualTo("INDICATIVE");
			assertThat(e.savings().avoidedKwh()).isEqualByComparingTo("706.834");
			assertThat(e.reporting().weatherAdjusted()).isFalse();
			assertThat(e.days()).hasSize(2);
			assertThat(e.seed()).isEqualTo(42);
		});
	}

	@Test
	void aDetectionShapedResultIsRejectedForAVerificationJob() throws Exception {
		UUID job = request("VJC-01");
		String detectionShaped = verificationResult(job).replace("\"kind\":\"VERIFICATION\"", "\"kind\":\"DETECTION\"");
		String sha = writeResult(job, detectionShaped);

		assertThatExceptionOfType(io.github.cgsaxto.energyops.analysis.internal.InvalidAnalysisResultException.class)
			.isThrownBy(() -> results.apply(new Completion(job, key(job), sha)));
	}

	@Test
	void theWatchdogRequestsAStuckVerificationAgainAsAVerification() throws Exception {
		UUID job = request("VJD-01");
		awaitRequest(job);

		watchdog.check(Instant.now().plus(Duration.ofMinutes(61)));

		assertThat(awaitRequest(job).get("kind").asString()).isEqualTo("VERIFICATION");
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private UUID request(String code) {
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
		return jobs.request(new VerificationJobs.Spec(building, "EN-2026-0099", "NON_WORKING_DAY_HIGH_USAGE",
				LocalDate.of(2026, 8, 8), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 3),
				Instant.parse("2026-10-08T13:10:00Z"), LocalDate.of(2026, 10, 9), LocalDate.of(2026, 10, 22), 42));
	}

	private String verificationResult(UUID job) {
		String sha = jdbc.sql("SELECT extract_sha256 FROM analysis_job WHERE id = ?").param(job).query(String.class)
			.single();
		String result = """
				{"schema_version":1,"job_id":"%s","kind":"VERIFICATION","extract_sha256":"%s","model_version":"fake",
				 "seed":42,"model":{"type":"TOWT","status":"FITTED","training_hours":1340,"parameters":152,
				   "cv_rmse":0.06,"nmbe":0.0,"passes_ashrae_g14":true},"low_confidence":false,
				 "recovery_outcome":"RECOVERED",
				 "fault":{"affected_days":2,"complete_days":2,"mean_excess_kwh":167.674},
				 "reporting":{"affected_days":4,"complete_days":4,"complete_share":1.0,"mean_excess_kwh":-9.034,
				   "ci_low_kwh":-13.066,"ci_high_kwh":-5.08,"band_share":1.0,"fault_reference_kwh":167.674,
				   "weather_adjusted":false,"estimated_read_share":0.0},
				 "savings":{"status":"INDICATIVE","reason":null,"fault_days_used":2,"fault_weeks":1,"temperature_term":false,
				   "avoided_kwh":706.834,"ci_low_kwh":null,"ci_high_kwh":null,"avoided_kwh_per_affected_day":176.709,
				   "bootstrap_ci_low_kwh":null,"bootstrap_ci_high_kwh":null,"ci_scale":null},
				 "naive":{"before_mean_kwh":230.211,"after_mean_kwh":59.752,"before_days":2,"after_days":4},
				 "days":[{"date":"2026-10-03","period":"FAULT","complete":true,"actual_kwh":252.9,"expected_kwh":65.6,
				          "excess_kwh":187.3,"avoided_kwh":null},
				         {"date":"2026-10-10","period":"REPORTING","complete":true,"actual_kwh":60.1,"expected_kwh":63.0,
				          "excess_kwh":-2.9,"avoided_kwh":172.6}]}
				""".formatted(job, sha);
		return result;
	}

	private String writeResult(UUID job, String result) {
		byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
		s3.putObject(r -> r.bucket(BUCKET).key(key(job)), RequestBody.fromBytes(bytes));
		return ExtractBuilder.sha256(bytes);
	}

	private static String key(UUID job) {
		return "jobs/" + job + "/results.json";
	}

	private byte[] object(String key) {
		return s3.getObjectAsBytes(r -> r.bucket(BUCKET).key(key)).asByteArray();
	}

	/** Receives (and deletes) the next request message for this job. */
	private JsonNode awaitRequest(UUID job) throws InterruptedException {
		String url = sqs.getQueueUrl(r -> r.queueName("analysis-requests")).join().queueUrl();
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (System.nanoTime() < deadline) {
			for (Message m : sqs.receiveMessage(r -> r.queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1)
				.visibilityTimeout(1)).join().messages()) {
				if (m.body().contains(job.toString())) {
					sqs.deleteMessage(r -> r.queueUrl(url).receiptHandle(m.receiptHandle())).join();
					return Contracts.JSON.readTree(m.body());
				}
			}
		}
		throw new AssertionError("no request for " + job);
	}
}
