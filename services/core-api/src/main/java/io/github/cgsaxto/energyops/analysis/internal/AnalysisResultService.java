package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.UUID;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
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
 * job and this extract, expected values only for the evaluated hours (threat model T3). Then, in one transaction:
 * record the job_id, complete the job, store candidates and hourly expectations, publish AnomalyDetected for new
 * candidates.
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

	private final AnalysisMetrics metrics;

	AnalysisResultService(ContractValidator contracts, JsonMapper json, JdbcClient jdbc, TransactionTemplate tx,
			S3Client s3, @Value("${energyops.storage.bucket}") String bucket, ApplicationEventPublisher events,
			AnalysisMetrics metrics) {
		this.metrics = metrics;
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
				SELECT id, kind, building_id, status, extract_sha256, evaluation_from, evaluation_to, triggered_by_batch
				 FROM analysis_job WHERE id = ?
				""").param(completion.jobId()).query().listOfRows().stream().findFirst();
		if (job.isEmpty()) {
			log.warn("Completion for unknown job {}; dropped", completion.jobId());
			return Outcome.UNKNOWN_JOB;
		}
		if (!"QUEUED".equals(job.get().get("status"))) {
			log.info("Result for a job that is {}; acknowledged without applying it", job.get().get("status"));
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
		boolean verification = "VERIFICATION".equals(job.get().get("kind"));
		contracts.require(result, verification ? "verification-result.schema.json" : "result.schema.json");
		if (!completion.jobId().toString().equals(result.get("job_id").asString())) {
			throw new InvalidAnalysisResultException("result belongs to job " + result.get("job_id").asString());
		}
		if (!job.get().get("extract_sha256").equals(result.get("extract_sha256").asString())) {
			throw new InvalidAnalysisResultException("result was computed from a different extract");
		}
		if (verification) {
			Outcome outcome = tx.execute(status -> applyVerificationOnce(completion, result));
			if (outcome == Outcome.APPLIED) {
				log.info("Verification result applied: {}, savings {}", result.get("recovery_outcome").asString(),
						result.get("savings").get("status").asString());
			}
			return outcome;
		}
		List<Expected> expected = expectedHours(result, ((Date) job.get().get("evaluation_from")).toLocalDate(),
				((Date) job.get().get("evaluation_to")).toLocalDate());
		UUID buildingId = (UUID) job.get().get("building_id");
		UUID batchId = (UUID) job.get().get("triggered_by_batch");
		Outcome outcome = tx.execute(status -> applyOnce(completion, buildingId, batchId, result, expected));
		if (outcome == Outcome.APPLIED) {
			log.info("Detection result applied: {} candidate(s) for {} to {}{}", result.get("candidates").size(),
					job.get().get("evaluation_from"), job.get().get("evaluation_to"),
					result.get("low_confidence").asBoolean() ? ", low confidence" : "");
		}
		else if (outcome == Outcome.ALREADY_APPLIED) {
			log.info("Result already applied; acknowledged again (a redelivery)");
		}
		return outcome;
	}

	private Outcome applyOnce(Completion completion, UUID buildingId, UUID batchId, JsonNode result,
			List<Expected> expected) {
		if (!firstApplication(completion)) {
			return Outcome.ALREADY_APPLIED;
		}
		completeJob(completion, result);
		for (JsonNode candidate : result.get("candidates")) {
			storeCandidate(completion.jobId(), buildingId, batchId, candidate);
		}
		storeExpected(completion.jobId(), buildingId, result.get("low_confidence").asBoolean(), expected);
		return Outcome.APPLIED;
	}

	/** Records the result once and announces it for the verification module, which prices and acts on it. */
	private Outcome applyVerificationOnce(Completion completion, JsonNode r) {
		if (!firstApplication(completion)) {
			return Outcome.ALREADY_APPLIED;
		}
		completeJob(completion, r);
		JsonNode m = r.get("model");
		JsonNode f = r.get("fault");
		JsonNode rep = r.get("reporting");
		JsonNode s = r.get("savings");
		JsonNode n = r.get("naive");
		List<VerificationAnalysed.Day> days = new ArrayList<>();
		for (JsonNode d : r.get("days")) {
			days.add(new VerificationAnalysed.Day(LocalDate.parse(d.get("date").asString()), d.get("period").asString(),
					d.get("complete").asBoolean(), decimalOrNull(d.get("actual_kwh")),
					decimalOrNull(d.get("expected_kwh")), decimalOrNull(d.get("excess_kwh")),
					decimalOrNull(d.get("avoided_kwh"))));
		}
		events.publishEvent(new VerificationAnalysed(completion.jobId(), completion.resultKey(),
				r.get("model_version").asString(), r.get("seed").asLong(),
				new VerificationAnalysed.Model(m.get("status").asString(), decimalOrNull(m.get("cv_rmse")),
						decimalOrNull(m.get("nmbe")), m.get("passes_ashrae_g14").asBoolean(),
						r.get("low_confidence").asBoolean()),
				r.get("recovery_outcome").asString(),
				new VerificationAnalysed.Fault(f.get("affected_days").asInt(), f.get("complete_days").asInt(),
						decimalOrNull(f.get("mean_excess_kwh"))),
				new VerificationAnalysed.Reporting(rep.get("affected_days").asInt(), rep.get("complete_days").asInt(),
						decimalOrNull(rep.get("complete_share")), decimalOrNull(rep.get("mean_excess_kwh")),
						decimalOrNull(rep.get("ci_low_kwh")), decimalOrNull(rep.get("ci_high_kwh")),
						decimalOrNull(rep.get("band_share")), decimalOrNull(rep.get("fault_reference_kwh")),
						rep.get("weather_adjusted").asBoolean(), decimalOrNull(rep.get("estimated_read_share"))),
				new VerificationAnalysed.Savings(s.get("status").asString(), textOrNull(s.get("reason")),
						s.get("fault_days_used").asInt(),
						s.get("fault_weeks").asInt(), s.get("temperature_term").asBoolean(),
						decimalOrNull(s.get("avoided_kwh")), decimalOrNull(s.get("ci_low_kwh")),
						decimalOrNull(s.get("ci_high_kwh")), decimalOrNull(s.get("avoided_kwh_per_affected_day")),
						decimalOrNull(s.get("bootstrap_ci_low_kwh")), decimalOrNull(s.get("bootstrap_ci_high_kwh")),
						decimalOrNull(s.get("ci_scale"))),
				new VerificationAnalysed.Naive(decimalOrNull(n.get("before_mean_kwh")),
						decimalOrNull(n.get("after_mean_kwh")), n.get("before_days").asInt(), n.get("after_days").asInt()),
				days));
		return Outcome.APPLIED;
	}

	private boolean firstApplication(Completion completion) {
		return jdbc.sql("""
				INSERT INTO applied_job_result (job_id) VALUES (?) ON CONFLICT DO NOTHING RETURNING job_id
				""").param(completion.jobId()).query(UUID.class).optional().isPresent();
	}

	private void completeJob(Completion completion, JsonNode result) {
		JsonNode model = result.get("model");
		jdbc.sql("""
				UPDATE analysis_job SET status = 'COMPLETED', completed_at = now(), result_key = ?, result_sha256 = ?,
				       model_version = ?, model_status = ?, cv_rmse = ?, nmbe = ?, low_confidence = ?
				WHERE id = ?
				RETURNING kind, created_at
				""").params(completion.resultKey(), completion.resultSha256(), result.get("model_version").asString(),
					model.get("status").asString(), decimalOrNull(model.get("cv_rmse")), decimalOrNull(model.get("nmbe")),
					result.get("low_confidence").asBoolean(), completion.jobId())
			.query((rs, n) -> {
				metrics.jobFinished(rs.getString("kind"), "COMPLETED",
						rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant());
				return true;
			})
			.optional();
	}

	record Expected(Instant hourStart, BigDecimal kwh, BigDecimal lower, BigDecimal upper) {
	}

	/** The result's hourly expectations; each must be an hour of the job's evaluation window (threat model T3). */
	private static List<Expected> expectedHours(JsonNode result, LocalDate from, LocalDate to) {
		Instant start = DublinTime.startOfDay(from);
		Instant end = DublinTime.startOfDay(to.plusDays(1));
		List<Expected> hours = new ArrayList<>();
		for (JsonNode e : result.get("expected")) {
			Instant hour = Instant.parse(e.get("hour_start_utc").asString());
			if (hour.isBefore(start) || !hour.isBefore(end) || hour.getEpochSecond() % 3600 != 0) {
				throw new InvalidAnalysisResultException("expected value outside the evaluation window: " + hour);
			}
			hours.add(new Expected(hour, e.get("expected_kwh").decimalValue(), e.get("lower_kwh").decimalValue(),
					e.get("upper_kwh").decimalValue()));
		}
		return hours;
	}

	/** Keeps, per hour, the expectation of the newest job (UUIDv7 ids sort by creation time, V010). */
	private void storeExpected(UUID jobId, UUID buildingId, boolean lowConfidence, List<Expected> expected) {
		for (Expected e : expected) {
			jdbc.sql("""
					INSERT INTO expected_consumption (building_id, hour_start, job_id, expected_kwh, lower_kwh, upper_kwh,
					                                  low_confidence)
					VALUES (?, ?, ?, ?, ?, ?, ?)
					ON CONFLICT (building_id, hour_start) DO UPDATE
					SET job_id = EXCLUDED.job_id, expected_kwh = EXCLUDED.expected_kwh, lower_kwh = EXCLUDED.lower_kwh,
					    upper_kwh = EXCLUDED.upper_kwh, low_confidence = EXCLUDED.low_confidence
					WHERE expected_consumption.job_id < EXCLUDED.job_id
					""").params(buildingId, e.hourStart().atOffset(ZoneOffset.UTC), jobId, e.kwh(), e.lower(), e.upper(),
						lowConfidence)
				.update();
		}
	}

	private void storeCandidate(UUID jobId, UUID buildingId, UUID batchId, JsonNode c) {
		LocalDate first = LocalDate.parse(c.get("first_day").asString());
		LocalDate last = LocalDate.parse(c.get("last_day").asString());
		BigDecimal actual = c.get("actual_kwh").decimalValue();
		BigDecimal expected = c.get("expected_kwh").decimalValue();
		BigDecimal excess = c.get("excess_kwh").decimalValue();
		BigDecimal score = c.get("score").decimalValue();
		List<LocalDate> unassessed = unassessedDays(c, first, last);
		Map<String, Object> row = jdbc.sql("""
				INSERT INTO anomaly_candidate (id, job_id, building_id, type, first_day, last_day, actual_kwh,
				                               expected_kwh, excess_kwh, score, unassessed_days)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS date[]))
				ON CONFLICT (building_id, type, first_day, last_day) DO UPDATE
				SET job_id = EXCLUDED.job_id, actual_kwh = EXCLUDED.actual_kwh, expected_kwh = EXCLUDED.expected_kwh,
				    excess_kwh = EXCLUDED.excess_kwh, score = EXCLUDED.score,
				    unassessed_days = EXCLUDED.unassessed_days, updated_at = now()
				RETURNING id, (xmax = 0) AS inserted
				""").params(Uuids.v7(), jobId, buildingId, c.get("type").asString(), first, last, actual, expected,
					excess, score, dateArray(unassessed))
			.query().singleRow();
		if (Boolean.TRUE.equals(row.get("inserted"))) {
			events.publishEvent(new AnomalyDetected((UUID) row.get("id"), jobId, buildingId, c.get("type").asString(),
					first, last, unassessed, actual, expected, excess, score, batchId));
		}
	}

	/**
	 * The candidate's days inside its span that weren't judged (6b-3). Each must lie strictly inside first..last
	 * and not be one of its evidence days: otherwise span and evidence would contradict each other (threat model
	 * T3: results are checked, not trusted).
	 */
	private static List<LocalDate> unassessedDays(JsonNode c, LocalDate first, LocalDate last) {
		Set<LocalDate> evidence = new HashSet<>();
		for (JsonNode d : c.get("days")) {
			evidence.add(LocalDate.parse(d.get("date").asString()));
		}
		List<LocalDate> unassessed = new ArrayList<>();
		for (JsonNode d : c.path("unassessed_days")) {
			LocalDate day = LocalDate.parse(d.asString());
			if (!day.isAfter(first) || !day.isBefore(last) || evidence.contains(day)) {
				throw new InvalidAnalysisResultException("unassessed day " + day + " isn't strictly inside the span "
						+ first + ".." + last + " or is also evidence");
			}
			unassessed.add(day);
		}
		return List.copyOf(new TreeSet<>(unassessed));
	}

	/** A PostgreSQL date[] literal, e.g. {2026-10-25}. */
	static String dateArray(List<LocalDate> days) {
		return days.stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}"));
	}

	private static String textOrNull(JsonNode node) {
		return node == null || node.isNull() ? null : node.asString();
	}

	private static BigDecimal decimalOrNull(JsonNode node) {
		return node == null || node.isNull() ? null : node.decimalValue();
	}
}
