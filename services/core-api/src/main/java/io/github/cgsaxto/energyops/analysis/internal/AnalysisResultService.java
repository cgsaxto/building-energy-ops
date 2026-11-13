package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies a completed analysis exactly once per job (ADR-0005). Checks, in order: message schema, job exists
 * and is still QUEUED, result key inside the job's prefix, result hash, result schema, result belongs to this
 * job and this extract (threat model T3). Then, in one transaction: record the job_id, complete the job, store
 * candidates, publish AnomalyDetected for new ones.
 */
@Service
class AnalysisResultService {

	private static final Logger log = LoggerFactory.getLogger(AnalysisResultService.class);

	enum Outcome {
		APPLIED, ALREADY_APPLIED, NOT_QUEUED, UNKNOWN_JOB
	}

	private final ContractValidator contracts;

	private final JsonMapper json;

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final S3Client s3;

	private final String bucket;

	private final ApplicationEventPublisher events;

	AnalysisResultService(ContractValidator contracts, JsonMapper json, JdbcClient jdbc, TransactionTemplate tx,
			S3Client s3, @Value("${energyops.storage.bucket}") String bucket, ApplicationEventPublisher events) {
		this.contracts = contracts;
		this.json = json;
		this.jdbc = jdbc;
		this.tx = tx;
		this.s3 = s3;
		this.bucket = bucket;
		this.events = events;
	}

	record Completion(UUID jobId, String resultKey, String resultSha256) {
	}

	Completion parse(String body) {
		JsonNode message = json.readTree(body);
		contracts.require(message, "completed.schema.json");
		return new Completion(UUID.fromString(message.get("job_id").asString()), message.get("result_key").asString(),
				message.get("result_sha256").asString());
	}

	Outcome apply(Completion completion) {
		Optional<Map<String, Object>> job = jdbc.sql("""
				SELECT id, building_id, status, extract_sha256 FROM analysis_job WHERE id = ?
				""").param(completion.jobId()).query().listOfRows().stream().findFirst();
		if (job.isEmpty()) {
			log.warn("Completion for unknown job {}; dropped", completion.jobId());
			return Outcome.UNKNOWN_JOB;
		}
		if (!"QUEUED".equals(job.get().get("status"))) {
			return Outcome.NOT_QUEUED; // already completed (a duplicate) or given up by the watchdog
		}
		String expectedKey = "jobs/" + completion.jobId() + "/results.json";
		if (!expectedKey.equals(completion.resultKey())) {
			throw new InvalidAnalysisResultException("result key outside the job's prefix: " + completion.resultKey());
		}
		byte[] bytes;
		try {
			bytes = s3.getObjectAsBytes(r -> r.bucket(bucket).key(expectedKey)).asByteArray();
		}
		catch (NoSuchKeyException e) {
			throw new InvalidAnalysisResultException("result object missing: " + expectedKey);
		}
		if (!ExtractBuilder.sha256(bytes).equals(completion.resultSha256())) {
			throw new InvalidAnalysisResultException("result hash differs from the completion message");
		}
		JsonNode result;
		try {
			result = json.readTree(bytes);
		}
		catch (JacksonException e) { // e.g. NaN, which Python's json writes unless told not to
			throw new InvalidAnalysisResultException("result is not strict JSON: " + e.getOriginalMessage());
		}
		contracts.require(result, "result.schema.json");
		if (!completion.jobId().toString().equals(result.get("job_id").asString())) {
			throw new InvalidAnalysisResultException("result belongs to job " + result.get("job_id").asString());
		}
		if (!job.get().get("extract_sha256").equals(result.get("extract_sha256").asString())) {
			throw new InvalidAnalysisResultException("result was computed from a different extract");
		}
		UUID buildingId = (UUID) job.get().get("building_id");
		return tx.execute(status -> applyOnce(completion, buildingId, result));
	}

	private Outcome applyOnce(Completion completion, UUID buildingId, JsonNode result) {
		boolean first = jdbc.sql("""
				INSERT INTO applied_job_result (job_id) VALUES (?) ON CONFLICT DO NOTHING RETURNING job_id
				""").param(completion.jobId()).query(UUID.class).optional().isPresent();
		if (!first) {
			return Outcome.ALREADY_APPLIED;
		}
		JsonNode model = result.get("model");
		jdbc.sql("""
				UPDATE analysis_job SET status = 'COMPLETED', completed_at = now(), result_key = ?, result_sha256 = ?,
				       model_version = ?, model_status = ?, cv_rmse = ?, nmbe = ?, low_confidence = ?
				WHERE id = ?
				""").params(completion.resultKey(), completion.resultSha256(), result.get("model_version").asString(),
					model.get("status").asString(), decimalOrNull(model.get("cv_rmse")), decimalOrNull(model.get("nmbe")),
					result.get("low_confidence").asBoolean(), completion.jobId())
			.update();
		for (JsonNode candidate : result.get("candidates")) {
			storeCandidate(completion.jobId(), buildingId, candidate);
		}
		return Outcome.APPLIED;
	}

	private void storeCandidate(UUID jobId, UUID buildingId, JsonNode c) {
		LocalDate first = LocalDate.parse(c.get("first_day").asString());
		LocalDate last = LocalDate.parse(c.get("last_day").asString());
		BigDecimal actual = c.get("actual_kwh").decimalValue();
		BigDecimal expected = c.get("expected_kwh").decimalValue();
		BigDecimal excess = c.get("excess_kwh").decimalValue();
		BigDecimal score = c.get("score").decimalValue();
		Map<String, Object> row = jdbc.sql("""
				INSERT INTO anomaly_candidate (id, job_id, building_id, type, first_day, last_day, actual_kwh,
				                               expected_kwh, excess_kwh, score)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (building_id, type, first_day, last_day) DO UPDATE
				SET job_id = EXCLUDED.job_id, actual_kwh = EXCLUDED.actual_kwh, expected_kwh = EXCLUDED.expected_kwh,
				    excess_kwh = EXCLUDED.excess_kwh, score = EXCLUDED.score, updated_at = now()
				RETURNING id, (xmax = 0) AS inserted
				""").params(Uuids.v7(), jobId, buildingId, c.get("type").asString(), first, last, actual, expected,
					excess, score)
			.query().singleRow();
		if (Boolean.TRUE.equals(row.get("inserted"))) {
			events.publishEvent(new AnomalyDetected((UUID) row.get("id"), jobId, buildingId, c.get("type").asString(),
					first, last, actual, expected, excess, score));
		}
	}

	private static BigDecimal decimalOrNull(JsonNode node) {
		return node == null || node.isNull() ? null : node.decimalValue();
	}
}
