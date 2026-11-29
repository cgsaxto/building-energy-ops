package io.github.cgsaxto.energyops.reports.internal;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingSummary;
import io.github.cgsaxto.energyops.buildings.BuildingScope;
import io.github.cgsaxto.energyops.cases.CaseRecords;
import io.github.cgsaxto.energyops.cases.CaseRecords.CaseRecord;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.verification.VerificationResults;
import io.github.cgsaxto.energyops.verification.VerificationResults.ReportData;
import io.github.cgsaxto.energyops.verification.VerificationResults.Summary;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Verification reports (VER-07, ADR-0024): rendered once per analysed, completed verification, stored in S3 with
 * the file's SHA-256, and read back checked against it.
 */
@Service
class ReportService {

	private static final Logger log = LoggerFactory.getLogger(ReportService.class);

	static final String PREFIX = "reports/";

	private final VerificationResults verifications;

	private final CaseRecords cases;

	private final BuildingDirectory buildings;

	private final StaffDirectory staff;

	private final ReportStore store;

	private final JdbcClient jdbc;

	private final Clock clock;

	private final VerificationReportRenderer renderer = new VerificationReportRenderer();

	ReportService(VerificationResults verifications, CaseRecords cases, BuildingDirectory buildings,
			StaffDirectory staff, ReportStore store, JdbcClient jdbc, Optional<Clock> clock) {
		this.verifications = verifications;
		this.cases = cases;
		this.buildings = buildings;
		this.staff = staff;
		this.store = store;
		this.jdbc = jdbc;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	record StoredReport(UUID verificationId, UUID caseId, String objectKey, String sha256, int sizeBytes,
			Instant generatedAt) {
	}

	/**
	 * Renders and stores the report of one verification, unless it already has one.
	 *
	 * @return whether the verification has a report now: false for one that hasn't completed an analysis
	 */
	boolean create(UUID verificationId) {
		if (find(verificationId).isPresent()) {
			return true;
		}
		Optional<ReportData> data = verifications.forReport(verificationId);
		if (data.isEmpty()) {
			return false;
		}
		ReportData d = data.get();
		CaseRecord c = cases.find(d.caseId())
			.orElseThrow(() -> new IllegalStateException("No case " + d.caseId() + " for verification " + verificationId));
		Instant generatedAt = clock.instant();
		byte[] pdf = renderer.render(model(d, c, generatedAt));
		String sha256 = sha256(pdf);
		// Named by its content: writers at the same time (two instances, or the listener and the catch-up) make
		// different files, since the generation time differs, and must not overwrite each other's. Whichever row
		// wins below, it describes the file it points to.
		String key = PREFIX + c.reference() + "/" + verificationId + "/" + sha256 + ".pdf";
		store.put(key, pdf, sha256);
		int inserted = jdbc.sql("""
				INSERT INTO verification_report (verification_id, case_id, object_key, sha256, size_bytes, generated_at)
				VALUES (?, ?, ?, ?, ?, ?)
				ON CONFLICT (verification_id) DO NOTHING
				""").params(verificationId, c.id(), key, sha256, pdf.length, OffsetDateTime.ofInstant(generatedAt, ZoneOffset.UTC))
			.update();
		if (inserted == 1) {
			log.info("Verification report for {} stored at {} ({} bytes, sha256 {})", c.reference(), key, pdf.length,
					sha256);
		}
		else {
			log.info("Another writer recorded the report of verification {} first; {} stays unused", verificationId, key);
		}
		return true;
	}

	/**
	 * Reports missed since {@code since} (the listener failed, or the app stopped in between): each is tried on its
	 * own, so one that keeps failing doesn't hold up the rest.
	 *
	 * @return how many were made
	 */
	int catchUp(Instant since) {
		int made = 0;
		for (UUID id : verifications.completedSince(since)) {
			if (find(id).isPresent()) {
				continue;
			}
			try {
				if (create(id)) {
					made++;
				}
			}
			catch (RuntimeException e) {
				log.warn("Verification report for {} failed; tried again at the next catch-up", id, e);
			}
		}
		return made;
	}

	Optional<StoredReport> find(UUID verificationId) {
		return jdbc.sql("SELECT * FROM verification_report WHERE verification_id = ?").param(verificationId)
			.query((rs, n) -> new StoredReport(rs.getObject("verification_id", UUID.class),
					rs.getObject("case_id", UUID.class), rs.getString("object_key"), rs.getString("sha256"),
					rs.getInt("size_bytes"), rs.getObject("generated_at", OffsetDateTime.class).toInstant()))
			.optional();
	}

	/** Newest first. */
	List<StoredReport> forCase(UUID caseId) {
		return jdbc.sql("SELECT * FROM verification_report WHERE case_id = ? ORDER BY generated_at DESC")
			.param(caseId)
			.query((rs, n) -> new StoredReport(rs.getObject("verification_id", UUID.class),
					rs.getObject("case_id", UUID.class), rs.getString("object_key"), rs.getString("sha256"),
					rs.getInt("size_bytes"), rs.getObject("generated_at", OffsetDateTime.class).toInstant()))
			.list();
	}

	/** The stored file, refused if it no longer matches the SHA-256 recorded when it was made. */
	byte[] read(StoredReport report) {
		byte[] pdf = store.get(report.objectKey());
		if (!sha256(pdf).equals(report.sha256())) {
			throw new ReportIntegrityException(report.objectKey());
		}
		return pdf;
	}

	private ReportModel model(ReportData d, CaseRecord c, Instant generatedAt) {
		Summary s = d.summary();
		BuildingSummary building = buildings.visible(BuildingScope.only(List.of(d.buildingId()))).stream()
			.findFirst()
			.orElseThrow(() -> new IllegalStateException("No building " + d.buildingId()));
		String resolvedBy = d.assignee() == null ? null
				: staff.bySubject(d.assignee())
					.map(m -> m.displayName() != null ? m.displayName() : m.username())
					.orElse(null);
		return new ReportModel(
				new ReportModel.CaseFacts(c.reference(), c.type(), c.severity(), building.code(), building.name(),
						d.firstAffectedDay(), c.rootCause(), c.rootCauseNote(), c.actionTaken(), c.resolvedAt(),
						resolvedBy),
				new ReportModel.Result(s.id(), d.baselineFrom(), d.baselineTo(), s.reportingFrom(), s.reportingTo(),
						s.completedAt(), d.modelVersion(), s.recoveryOutcome(), s.savingsStatus(), s.savingsReason(),
						s.faultDaysUsed(), s.bandShare(), s.weatherAdjusted(), s.cvRmse(), s.nmbe(), s.lowConfidence(),
						s.avoidedKwh(), s.avoidedCiLowKwh(), s.avoidedCiHighKwh(), s.avoidedEur(), s.avoidedKgCo2(),
						d.affectedDaysPerYear(), s.annualKwh(), s.annualEur(), s.annualKgCo2()),
				s.days().stream()
					.map(day -> new ReportModel.Day(day.date(), day.period(), day.complete(), day.actualKwh(),
							day.expectedKwh(), day.excessKwh(), day.avoidedKwh()))
					.toList(),
				generatedAt);
	}

	static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** A stored report whose bytes no longer match its recorded SHA-256. */
	static final class ReportIntegrityException extends RuntimeException {

		private static final long serialVersionUID = 1L;

		ReportIntegrityException(String key) {
			super("The stored report " + key + " doesn't match the SHA-256 recorded when it was made");
		}
	}
}
