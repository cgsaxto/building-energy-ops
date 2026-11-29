package io.github.cgsaxto.energyops.ingestion.internal;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.buildings.MeterDirectory;
import io.github.cgsaxto.energyops.buildings.MeterDirectory.MeterRef;
import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.ingestion.ImportFailed;
import io.github.cgsaxto.energyops.ingestion.ReadingsImported;
import io.github.cgsaxto.energyops.ingestion.ReadingsImported.AffectedMeter;
import io.github.cgsaxto.energyops.ingestion.ReadingsRevised;
import io.github.cgsaxto.energyops.ingestion.domain.MeterFileParser;
import io.github.cgsaxto.energyops.ingestion.domain.ParseResult;
import io.github.cgsaxto.energyops.ingestion.domain.ParsedReading;
import io.github.cgsaxto.energyops.ingestion.domain.Rejection;
import io.github.cgsaxto.energyops.ingestion.domain.RejectionReason;
import io.github.cgsaxto.energyops.ingestion.domain.ResendPolicy;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.BatchStamp;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.IncomingReading;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.Outcome;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.Plan;
import io.github.cgsaxto.energyops.ingestion.domain.UnsupportedMeterFileException;
import io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.NewBatch;
import io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.Pending;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The import pipeline (ADR-0009, ADR-0019, ADR-0020): enqueue → claim → parse → apply in one transaction.
 *
 * <p>Batches are processed one at a time in {@code batch_seq} order. A batch that throws stays RECEIVED and
 * is retried on the next run, up to {@code maxAttempts}; then it is marked FAILED.
 */
@Service
@EnableConfigurationProperties(IngestionProperties.class)
public class ImportService {

	private static final Logger log = LoggerFactory.getLogger(ImportService.class);

	/** How long a worker may hold a batch before another worker may take it over (crash recovery). */
	static final java.time.Duration LEASE = java.time.Duration.ofMinutes(10);

	private static final DateTimeFormatter ARCHIVE_PATH = DateTimeFormatter.ofPattern("uuuu/MM/dd").withZone(ZoneOffset.UTC);

	/** What one call of {@link #processNext()} did. */
	public enum Step {
		NOTHING_PENDING, PROCESSED, ATTEMPT_FAILED
	}

	/** Result of submitting a file: either a new batch, or the successful batch that already imported it. */
	record Submission(ImportBatchView batch, boolean alreadyImported) {
	}

	private final ImportBatchRepository batches;

	private final ReadingStore readings;

	private final DataQualityStore dataQuality;

	private final RawFileStore files;

	private final MeterDirectory meters;

	private final ApplicationEventPublisher events;

	private final TransactionTemplate tx;

	private final IngestionProperties properties;

	private final Clock clock;

	private final MeterFileParser parser = new MeterFileParser();

	private final ObservationRegistry observations;

	ImportService(ImportBatchRepository batches, ReadingStore readings, DataQualityStore dataQuality,
			RawFileStore files, MeterDirectory meters,
			ApplicationEventPublisher events, TransactionTemplate tx, IngestionProperties properties,
			ObservationRegistry observations, Optional<Clock> clock) {
		this.observations = observations;
		this.batches = batches;
		this.readings = readings;
		this.dataQuality = dataQuality;
		this.files = files;
		this.meters = meters;
		this.events = events;
		this.tx = tx;
		this.properties = properties;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	// --- Enqueue -------------------------------------------------------------------------------------

	Submission submitUpload(String filename, byte[] content, Instant sourceAsOf, String submittedBy) {
		Instant now = clock.instant();
		return enqueue("UPLOAD", filename, content, sourceAsOf == null ? now : sourceAsOf, sourceAsOf != null, now,
				submittedBy);
	}

	/** Moves every top-level file of the drop folder into the archive and enqueues it. */
	public int scanDropFolder() {
		int queued = 0;
		for (RawFileStore.StoredObject object : files.listTopLevel(properties.dropPrefix())) {
			byte[] content = files.get(object.key());
			String filename = object.key().substring(properties.dropPrefix().length());
			// source_as_of = when the provider delivered the file (ADR-0020).
			// LastModified is derived, not an explicit source version: a re-dropped file is a resend.
			enqueue("SCHEDULED", filename, content, object.lastModified(), false, clock.instant(), "drop-scan");
			// Deleted only after the batch row exists. A crash in between re-enqueues the file on the next
			// scan, and the worker marks the copy DUPLICATE.
			files.delete(object.key());
			queued++;
		}
		return queued;
	}

	private Submission enqueue(String source, String filename, byte[] content, Instant sourceAsOf,
			boolean sourceAsOfExplicit, Instant receivedAt, String submittedBy) {
		if (content.length > properties.maxFileSize().toBytes()) {
			throw new IllegalArgumentException("File exceeds " + properties.maxFileSize());
		}
		String sha256 = sha256(content);
		Optional<ImportBatchRepository.Successful> latest = batches.latestSuccessfulBySha(sha256);
		if (ResendPolicy.isDuplicate(latest.map(s -> new ResendPolicy.PreviousImport(s.sourceAsOf())),
				sourceAsOfExplicit, sourceAsOf)) {
			return new Submission(batches.find(latest.orElseThrow().id()).orElseThrow(), true);
		}
		UUID id = Uuids.v7();
		String key = properties.archivePrefix() + ARCHIVE_PATH.format(receivedAt) + "/" + id + "-" + safe(filename);
		files.put(key, content);
		batches.insertReceived(new NewBatch(id, source, filename, sha256, content.length, key, sourceAsOf,
				sourceAsOfExplicit, receivedAt, submittedBy));
		return new Submission(batches.find(id).orElseThrow(), false);
	}

	// --- Process -------------------------------------------------------------------------------------

	/**
	 * Processes pending batches in order until none is left or an attempt fails; a failed batch is retried on
	 * the next run, which keeps transient S3 or database errors from burning through all attempts at once.
	 *
	 * @return the number of batches that reached a final status
	 */
	public int processPending() {
		int processed = 0;
		while (processNext() == Step.PROCESSED) {
			processed++;
		}
		return processed;
	}

	public Step processNext() {
		Optional<ImportBatchRepository.Claimed> claimed = tx.execute(status -> batches.claimNext(LEASE));
		if (claimed == null || claimed.isEmpty()) {
			return Step.NOTHING_PENDING;
		}
		UUID id = claimed.get().id();
		if (claimed.get().attempts() > properties.maxAttempts()) {
			tx.executeWithoutResult(status -> {
				Pending batch = batches.lockForProcessing(id);
				String reason = "Processing failed " + properties.maxAttempts() + " times; see logs";
				batches.markFailed(id, reason, null, Map.of(), Map.of(), List.of());
				events.publishEvent(new ImportFailed(id, batch.originalFilename(), reason));
			});
			return Step.PROCESSED;
		}
		try {
			process(id);
			return Step.PROCESSED;
		}
		catch (RuntimeException e) {
			log.warn("Import batch {} attempt {} failed; it stays RECEIVED", id, claimed.get().attempts(), e);
			tx.executeWithoutResult(status -> batches.releaseLease(id));
			return Step.ATTEMPT_FAILED;
		}
	}

	private void process(UUID id) {
		// The start of a trace: what the batch sets off (detection, its analysis, a case) joins it. Every log line
		// while processing it carries the batch (NFR-05).
		Observation.createNotStarted("energyops.import.batch.process", observations)
			.contextualName("import batch")
			.highCardinalityKeyValue("energyops.batch.id", id.toString())
			.observe(() -> {
				try (MDC.MDCCloseable _ = MDC.putCloseable("batch.id", id.toString())) {
					processBatch(id);
				}
			});
	}

	private void processBatch(UUID id) {
		Pending peek = tx.execute(status -> batches.lockForProcessing(id));
		if (peek == null || !ImportBatchRepository.RECEIVED.equals(peek.status())) {
			return;
		}
		byte[] content = files.get(peek.s3Key()); // outside the transaction: no DB locks held during S3 I/O
		ParseResult parsed;
		try {
			parsed = parser.parse(new InputStreamReader(new java.io.ByteArrayInputStream(content), StandardCharsets.UTF_8));
		}
		catch (UnsupportedMeterFileException e) {
			failWholeFile(id, peek.originalFilename(), peek.s3Key(), e.getMessage());
			return;
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		boolean failed = Boolean.TRUE.equals(tx.execute(status -> apply(id, parsed)));
		if (failed) {
			copyToFailedFolder(peek.s3Key(), peek.originalFilename(), id);
		}
	}

	/** One transaction: either all readings and the COMPLETED status, or nothing but the FAILED report. */
	private boolean apply(UUID id, ParseResult parsed) {
		Pending batch = batches.lockForProcessing(id);
		if (!ImportBatchRepository.RECEIVED.equals(batch.status())) {
			return false; // processed meanwhile
		}
		// Same rule as at enqueue time; catches a drop-scan crash between archiving and deleting a file.
		Optional<ImportBatchRepository.Successful> latest = batches.latestSuccessfulBySha(batch.fileSha256());
		if (ResendPolicy.isDuplicate(latest.map(s -> new ResendPolicy.PreviousImport(s.sourceAsOf())),
				batch.sourceAsOfExplicit(), batch.sourceAsOf())) {
			batches.markDuplicate(id, latest.orElseThrow().id());
			return false;
		}

		Set<Mprn> mprns = parsed.readings().stream().map(ParsedReading::mprn).collect(Collectors.toSet());
		Map<Mprn, MeterRef> known = meters.findByMprns(mprns);
		List<Rejection> rejections = new ArrayList<>(parsed.rejections());
		List<ParsedReading> accepted = new ArrayList<>();
		for (ParsedReading reading : parsed.readings()) {
			if (known.containsKey(reading.mprn())) {
				accepted.add(reading);
			}
			else {
				rejections.add(new Rejection(reading.line(), RejectionReason.UNKNOWN_MPRN, "MPRN not registered"));
			}
		}
		rejections.sort(Comparator.comparingInt(Rejection::line));
		int counted = rejections.size() - parsed.exemptAmbiguous();
		int candidates = parsed.dataRows() - parsed.ignoredExport();
		boolean overThreshold = candidates > 0 && java.math.BigDecimal.valueOf(counted)
			.compareTo(properties.maxRejectedShare().multiply(java.math.BigDecimal.valueOf(candidates))) > 0;

		Map<String, Integer> rows = new LinkedHashMap<>();
		rows.put("data", parsed.dataRows());
		rows.put("rejected", rejections.size());
		rows.put("rejected_counted", counted);
		rows.put("exempt_ambiguous", parsed.exemptAmbiguous());
		rows.put("ignored_export", parsed.ignoredExport());
		rows.put("duplicate_identical", parsed.duplicateIdentical());
		Map<String, Long> byReason = rejections.stream()
			.collect(Collectors.groupingBy(r -> r.reason().name(), java.util.TreeMap::new, Collectors.counting()));
		List<Rejection> report = rejections.stream().limit(properties.maxRejectionsInReport()).toList();

		if (overThreshold) {
			rows.put("accepted", 0);
			String reason = "%d of %d rows rejected (counted), above the %s%% threshold".formatted(counted, candidates,
					properties.maxRejectedShare().movePointRight(2).stripTrailingZeros().toPlainString());
			batches.markFailed(id, reason, parsed.format().name(), rows, byReason, report);
			events.publishEvent(new ImportFailed(id, batch.originalFilename(), reason));
			return true;
		}

		Map<MeterRef, List<ParsedReading>> byMeter = accepted.stream()
			.collect(Collectors.groupingBy(r -> known.get(r.mprn())));
		readings.lockMeters(byMeter.keySet().stream().map(MeterRef::meterId).toList());
		BatchStamp stamp = new BatchStamp(batch.sourceAsOf(), batch.batchSeq());
		Map<Outcome, Integer> totals = new java.util.EnumMap<>(Outcome.class);
		List<AffectedMeter> imported = new ArrayList<>();
		List<AffectedMeter> revised = new ArrayList<>();
		byMeter.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().meterId().toString())).forEach(entry -> {
			MeterRef meter = entry.getKey();
			List<ParsedReading> meterReadings = entry.getValue();
			Instant from = meterReadings.stream().map(ParsedReading::intervalStart).min(Comparator.naturalOrder()).orElseThrow();
			Instant to = meterReadings.stream().map(ParsedReading::intervalStart).max(Comparator.naturalOrder()).orElseThrow();
			Plan plan = RevisionPlanner.plan(readings.revisions(meter.meterId(), from, to),
					meterReadings.stream().map(r -> new IncomingReading(r.intervalStart(), r.kwh(), r.quality())).toList(),
					stamp);
			readings.insert(meter.meterId(), id, stamp, plan.inserts());
			plan.counts().forEach((outcome, n) -> totals.merge(outcome, n, Integer::sum));
			if (!plan.inserts().isEmpty()) {
				imported.add(affected(meter, plan.inserts().stream().map(RevisionPlanner.PlannedRevision::intervalStart).toList()));
			}
			if (!plan.revisedIntervals().isEmpty()) {
				revised.add(affected(meter, plan.revisedIntervals()));
			}
			checkDataQuality(meter, meterReadings, batch.sourceAsOf(), id);
		});

		rows.put("accepted", accepted.size());
		rows.put("new", totals.getOrDefault(Outcome.NEW, 0));
		rows.put("unchanged", totals.getOrDefault(Outcome.UNCHANGED, 0));
		rows.put("confirmed", totals.getOrDefault(Outcome.CONFIRMED, 0));
		rows.put("revised", totals.getOrDefault(Outcome.REVISED, 0));
		rows.put("superseded_on_arrival", totals.getOrDefault(Outcome.SUPERSEDED_ON_ARRIVAL, 0));
		batches.markCompleted(id, rejections.isEmpty() ? "COMPLETED" : "COMPLETED_WITH_REJECTIONS",
				parsed.format().name(), rows, byReason, report);
		log.info("Import batch {} {}: {} readings accepted ({} new, {} revised), {} rejected", batch.batchSeq(),
				rejections.isEmpty() ? "completed" : "completed with rejections", accepted.size(), rows.get("new"),
				rows.get("revised"), rejections.size());
		if (!imported.isEmpty()) {
			events.publishEvent(new ReadingsImported(id, imported));
		}
		if (!revised.isEmpty()) {
			events.publishEvent(new ReadingsRevised(id, revised));
		}
		return false;
	}

	/**
	 * DQ-01 on the meter's effective readings for every day the batch touched, in the same transaction as the
	 * import. Looks back far enough to see estimated streaks that started before the batch.
	 */
	private void checkDataQuality(MeterRef meter, List<ParsedReading> batchReadings, Instant sourceAsOf, UUID batchId) {
		Set<LocalDate> days = batchReadings.stream().map(ParsedReading::localDay).collect(Collectors.toSet());
		LocalDate from = days.stream().min(Comparator.naturalOrder()).orElseThrow();
		LocalDate to = days.stream().max(Comparator.naturalOrder()).orElseThrow();
		LocalDate firstDayEver = dataQuality.firstDay(meter.meterId()).orElse(from);
		var effective = dataQuality.effectiveReadings(meter.meterId(),
				from.minusDays(io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.MIN_ESTIMATED_DAYS), to);
		for (var issue : io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.check(effective, days,
				firstDayEver, sourceAsOf)) {
			dataQuality.insertIfNew(meter.meterId(), issue, batchId).ifPresent(findingId -> events.publishEvent(
					new io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound(findingId, meter.meterId(),
							meter.buildingId(), issue.type().name(), issue.day(), batchId)));
		}
	}

	private void failWholeFile(UUID id, String filename, String s3Key, String reason) {
		tx.executeWithoutResult(status -> {
			batches.lockForProcessing(id);
			batches.markFailed(id, reason, null, Map.of("data", 0), Map.of(), List.of());
			events.publishEvent(new ImportFailed(id, filename, reason));
		});
		copyToFailedFolder(s3Key, filename, id);
	}

	private void copyToFailedFolder(String s3Key, String filename, UUID id) {
		try {
			files.copy(s3Key, properties.failedPrefix() + id + "-" + safe(filename));
		}
		catch (RuntimeException e) {
			log.warn("Couldn't copy failed batch {} to the failed folder; the archive copy remains", id, e);
		}
	}

	private static AffectedMeter affected(MeterRef meter, List<Instant> starts) {
		LocalDate first = starts.stream().map(io.github.cgsaxto.energyops.shared.time.DublinTime::localDate)
			.min(Comparator.naturalOrder()).orElseThrow();
		LocalDate last = starts.stream().map(io.github.cgsaxto.energyops.shared.time.DublinTime::localDate)
			.max(Comparator.naturalOrder()).orElseThrow();
		return new AffectedMeter(meter.meterId(), meter.buildingId(), first, last);
	}

	static String sha256(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Keeps S3 keys predictable: letters, digits, dot, dash and underscore only. */
	private static String safe(String filename) {
		String cleaned = filename == null ? "" : filename.replaceAll("[^A-Za-z0-9._-]", "_");
		return cleaned.isBlank() ? "file.csv" : cleaned;
	}
}
