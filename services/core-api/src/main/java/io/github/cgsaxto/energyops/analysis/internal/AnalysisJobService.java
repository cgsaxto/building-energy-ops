package io.github.cgsaxto.energyops.analysis.internal;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.analysis.AnalysisRequested;
import io.github.cgsaxto.energyops.analysis.VerificationJobs;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.analysis.internal.DetectionWindows.Window;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.id.Uuids;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates detection jobs: writes the extract and manifest to {@code jobs/{id}/}, records the job and announces
 * it with {@link AnalysisRequested} (outbox, ADR-0005). S3 objects are written before the row commits; if the
 * transaction rolls back they remain as unreferenced files, which is harmless.
 */
@Service
@EnableConfigurationProperties({ AnalysisProperties.class, VerificationProperties.class })
class AnalysisJobService implements VerificationJobs {

	private final ExtractBuilder extracts;

	private final S3Client s3;

	private final String bucket;

	private final JdbcClient jdbc;

	private final JsonMapper json;

	private final ApplicationEventPublisher events;

	private final AnalysisProperties properties;

	private final VerificationProperties verification;

	private final BuildingDirectory buildings;

	private final ContractValidator contracts;

	private final WorkingCalendar calendar;

	private final TrainingExclusions exclusions;

	AnalysisJobService(ExtractBuilder extracts, S3Client s3, @Value("${energyops.storage.bucket}") String bucket,
			JdbcClient jdbc, JsonMapper json, ApplicationEventPublisher events, AnalysisProperties properties,
			VerificationProperties verification, BuildingDirectory buildings, ContractValidator contracts,
			WorkingCalendar calendar, TrainingExclusions exclusions) {
		this.calendar = calendar;
		this.exclusions = exclusions;
		this.verification = verification;
		this.buildings = buildings;
		this.contracts = contracts;
		this.extracts = extracts;
		this.s3 = s3;
		this.bucket = bucket;
		this.jdbc = jdbc;
		this.json = json;
		this.events = events;
		this.properties = properties;
	}

	/** The job's inputs, without storing anything; also used to produce the cross-language contract sample. */
	record Prepared(UUID jobId, Window training, Window evaluation, ExtractBuilder.Extract extract, byte[] manifest,
			String extractKey, String manifestKey) {
	}

	Prepared prepare(UUID jobId, BuildingInfo building, Window evaluation) {
		Window training = trainingWindow(building, evaluation);
		ExtractBuilder.Extract extract = extracts.build(building, training.from(), evaluation.to());
		String prefix = "jobs/" + jobId + "/";
		byte[] manifest = Manifest.detection(json, jobId, building.code(), training, evaluation, properties,
				prefix + "extract.csv.gz", extract);
		return new Prepared(jobId, training, evaluation, extract, manifest, prefix + "extract.csv.gz",
				prefix + "manifest.json");
	}

	/** {@link DetectionWindows#training}: the same calendar and exclusions the extract will use. */
	private Window trainingWindow(BuildingInfo building, Window evaluation) {
		OrganisationCalendar organisation = calendar.current();
		Window longest = evaluation.trainingWindow(Math.max(properties.trainingWeeks(), properties.maxTrainingWeeks()));
		Set<LocalDate> excluded = exclusions.excludedDays(building.id(), longest.from(), longest.to());
		return DetectionWindows.training(evaluation, properties.trainingWeeks(), properties.maxTrainingWeeks(),
				properties.minNonWorkingTrainingDays(), day -> !organisation.isWorkingDay(day) && !excluded.contains(day));
	}

	@Transactional
	UUID createDetectionJob(BuildingInfo building, Window evaluation, UUID triggeredByBatch) {
		Prepared job = prepare(Uuids.v7(), building, evaluation);
		put(job.extractKey(), job.extract().gzip(), "application/gzip");
		put(job.manifestKey(), job.manifest(), "application/json");
		jdbc.sql("""
				INSERT INTO analysis_job (id, kind, building_id, training_from, training_to, evaluation_from,
				                          evaluation_to, status, parameters, manifest_key, extract_key, extract_sha256,
				                          extract_rows, triggered_by_batch, last_requested_at)
				VALUES (?, 'DETECTION', ?, ?, ?, ?, ?, 'QUEUED', CAST(? AS jsonb), ?, ?, ?, ?, ?, now())
				""").params(job.jobId(), building.id(), job.training().from(), job.training().to(),
					evaluation.from(), evaluation.to(), json.writeValueAsString(Manifest.parameters(properties)),
					job.manifestKey(), job.extractKey(), job.extract().sha256(), job.extract().rows(), triggeredByBatch)
			.update();
		events.publishEvent(new AnalysisRequested(job.jobId(), "DETECTION", job.manifestKey()));
		return job.jobId();
	}

	/**
	 * A VERIFICATION job: one extract over the normal baseline, the fault and the reporting period, checked against
	 * the contract before it is stored (docs/analytics.md §4).
	 */
	@Override
	@Transactional
	public UUID request(Spec spec) {
		BuildingInfo building = buildings.building(spec.buildingId())
			.orElseThrow(() -> new IllegalArgumentException("No building " + spec.buildingId()));
		UUID jobId = Uuids.v7();
		String prefix = "jobs/" + jobId + "/";
		ExtractBuilder.Extract extract = extracts.build(building, spec.trainingFrom(), spec.reportingTo());
		byte[] manifest = Manifest.verification(json, jobId, building.code(), spec, verification,
				prefix + "extract.csv.gz", extract);
		contracts.require(json.readTree(manifest), "verification-manifest.schema.json");
		put(prefix + "extract.csv.gz", extract.gzip(), "application/gzip");
		put(prefix + "manifest.json", manifest, "application/json");
		jdbc.sql("""
				INSERT INTO analysis_job (id, kind, building_id, training_from, training_to, evaluation_from,
				                          evaluation_to, status, parameters, manifest_key, extract_key, extract_sha256,
				                          extract_rows, last_requested_at)
				VALUES (?, 'VERIFICATION', ?, ?, ?, ?, ?, 'QUEUED', CAST(? AS jsonb), ?, ?, ?, ?, now())
				""").params(jobId, building.id(), spec.trainingFrom(), spec.trainingTo(), spec.reportingFrom(),
					spec.reportingTo(),
					json.writeValueAsString(Manifest.verificationParameters(verification, spec.seed())),
					prefix + "manifest.json", prefix + "extract.csv.gz", extract.sha256(), extract.rows())
			.update();
		events.publishEvent(new AnalysisRequested(jobId, "VERIFICATION", prefix + "manifest.json"));
		return jobId;
	}

	private void put(String key, byte[] data, String contentType) {
		s3.putObject(r -> r.bucket(bucket).key(key).contentType(contentType), RequestBody.fromBytes(data));
	}
}
