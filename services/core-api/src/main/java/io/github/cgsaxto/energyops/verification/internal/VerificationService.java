package io.github.cgsaxto.energyops.verification.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.analysis.VerificationJobs;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery.HourlyConsumption;
import io.github.cgsaxto.energyops.ingestion.ReadingsImported;
import io.github.cgsaxto.energyops.ingestion.ReadingsRevised;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.verification.VerificationCompleted;
import io.github.cgsaxto.energyops.verification.VerificationDeferred;
import io.github.cgsaxto.energyops.verification.VerificationScheduler;
import io.github.cgsaxto.energyops.verification.internal.ReportingPeriods.Period;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Schedules a verification when a case is resolved, runs it once the reporting period's data has arrived, and
 * records the analysis result (VER-01, docs/analytics.md §4). The affected days of the reporting period come
 * from the organisation calendar (BLD-05), as do those the analysis evaluates.
 */
@Service
class VerificationService implements VerificationScheduler {

	private static final Logger log = LoggerFactory.getLogger(VerificationService.class);

	/** Types verified by the analysis service. */
	static final Set<String> ANALYSED_TYPES = Set.of("NON_WORKING_DAY_HIGH_USAGE");

	/** Types verified on their meter, in core-api: clean days in a row (docs/case-lifecycle.md). */
	static final Set<String> METER_TYPES = Set.of("DATA_QUALITY");

	/** Types whose verification is deferred (CaseType#verifiable): recorded, not run. */
	static final Map<String, String> DEFERRED_TYPES = Map.of("AFTER_HOURS_BASELOAD_CREEP",
			"Baseload creep isn't verified from readings yet: check on site that the night-time base load is back "
					+ "down, then the energy manager closes the case as unverified.");

	/** The share of a day's meter-intervals that must have arrived before its data counts as delivered. */
	static final double ARRIVED_SHARE = 0.9;

	/** As AnomalyCase.MAX_EXTENSIONS: the case and its verifications extend together. */
	static final int MAX_EXTENSIONS = 2;

	private final JdbcClient jdbc;

	private final VerificationJobs jobs;

	private final BuildingDirectory buildings;

	private final MeterDataQuery data;

	private final WorkingCalendar calendar;

	private final Clock clock;

	private final ApplicationEventPublisher events;

	VerificationService(JdbcClient jdbc, VerificationJobs jobs, BuildingDirectory buildings, MeterDataQuery data,
			WorkingCalendar calendar, ApplicationEventPublisher events, Optional<Clock> clock) {
		this.events = events;
		this.jdbc = jdbc;
		this.jobs = jobs;
		this.buildings = buildings;
		this.data = data;
		this.calendar = calendar;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/** @param meterId and no baseline: a data-quality case's meter verification */
	record Scheduled(UUID id, UUID caseId, String reference, UUID buildingId, UUID meterId, String type,
			LocalDate firstAffectedDay, Instant resolvedAt, Period baseline, Period reporting, long seed, int extensions,
			String assignee) {

		boolean onMeter() {
			return meterId != null;
		}
	}

	@Override
	@Transactional
	public void schedule(ResolvedCase resolved) {
		LocalDate resolvedOn = DublinTime.localDate(resolved.resolvedAt());
		boolean onMeter = METER_TYPES.contains(resolved.type());
		if (DEFERRED_TYPES.containsKey(resolved.type())) {
			defer(resolved, resolvedOn);
			return;
		}
		if (!onMeter && !ANALYSED_TYPES.contains(resolved.type())) {
			log.warn("No verification defined for {} ({})", resolved.reference(), resolved.type());
			return;
		}
		OrganisationCalendar organisation = calendar.current();
		Period reporting = onMeter ? ReportingPeriods.meterClean(resolvedOn)
				: ReportingPeriods.reporting(resolvedOn, day -> !organisation.isWorkingDay(day));
		Period baseline = onMeter ? null : ReportingPeriods.baseline(resolved.firstAffectedDay());
		Scheduled scheduled = insert(resolved.caseId(), resolved.reference(), resolved.buildingId(),
				onMeter ? resolved.meterId() : null, resolved.type(), resolved.firstAffectedDay(), resolved.resolvedAt(),
				baseline, reporting, 0, resolved.assignee(), null);
		log.info("Verification of {} scheduled: reporting {} to {}", resolved.reference(), reporting.from(),
				reporting.to());
		if (arrived(scheduled)) {
			start(scheduled); // the data was already there, e.g. a case resolved after the fact
		}
	}

	/**
	 * Records a DEFERRED verification: no baseline, no job; its reporting period is the one an analysed verification
	 * would have had, for reference. Announced so the case history and the people concerned learn of it.
	 */
	private void defer(ResolvedCase resolved, LocalDate resolvedOn) {
		String reason = DEFERRED_TYPES.get(resolved.type());
		Period reporting = ReportingPeriods.reporting(resolvedOn, day -> !calendar.current().isWorkingDay(day));
		UUID id = Uuids.v7();
		jdbc.sql("""
				INSERT INTO verification (id, case_id, case_reference, building_id, case_type, first_affected_day,
				                          resolved_at, reporting_from, reporting_to, extensions, status, seed,
				                          created_at, assignee_subject, deferral_reason)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'DEFERRED', 0, ?, ?, ?)
				""").params(id, resolved.caseId(), resolved.reference(), resolved.buildingId(), resolved.type(),
					resolved.firstAffectedDay(), utc(resolved.resolvedAt()), reporting.from(), reporting.to(),
					utc(clock.instant()), resolved.assignee(), reason)
			.update();
		log.info("Verification of {} deferred: {} isn't verified from readings yet", resolved.reference(),
				resolved.type());
		events.publishEvent(new VerificationDeferred(id, resolved.caseId(), resolved.reference(), resolved.buildingId(),
				resolved.assignee(), resolved.type(), reason));
	}

	/** After each import: run the scheduled verifications of the buildings whose reporting data is now in. */
	@ApplicationModuleListener
	void on(ReadingsImported event) {
		Map<UUID, LocalDate> lastDayByBuilding = event.meters().stream().collect(Collectors.toMap(
				ReadingsImported.AffectedMeter::buildingId, ReadingsImported.AffectedMeter::lastDay,
				(a, b) -> a.isAfter(b) ? a : b));
		lastDayByBuilding.forEach((building, lastDay) -> {
			for (Scheduled s : scheduled(building, lastDay)) {
				if (arrived(s)) {
					start(s);
				}
			}
		});
	}

	/**
	 * Safety net for data that never fully arrives: a verification still waiting {@code graceDays} after its
	 * reporting period runs anyway, and the analysis judges what data there is (INSUFFICIENT_DATA if too little).
	 *
	 * @return how many were started
	 */
	@Transactional
	int runOverdue(LocalDate today, int graceDays) {
		List<Scheduled> overdue = jdbc.sql("SELECT * FROM verification WHERE status = 'SCHEDULED' AND reporting_to < ?")
			.param(today.minusDays(graceDays)).query((rs, n) -> row(rs)).list();
		overdue.forEach(this::start);
		return overdue.size();
	}

	/**
	 * Records the analysis result, prices it, and announces it. An INSUFFICIENT_DATA result is followed by a
	 * new verification over a reporting period one week longer, at most {@value #MAX_EXTENSIONS} times
	 * (docs/case-lifecycle.md, MONITORING → MONITORING).
	 */
	@ApplicationModuleListener
	void on(VerificationAnalysed e) {
		Optional<Scheduled> running = jdbc.sql("SELECT * FROM verification WHERE job_id = ? AND status = 'RUNNING'")
			.param(e.jobId()).query((rs, n) -> row(rs)).optional();
		if (running.isEmpty()) {
			return; // already recorded, or failed meanwhile
		}
		Scheduled v = running.get();
		OrganisationCalendar organisation = calendar.current();
		SavingsPricing.Priced priced = SavingsPricing.price(e.days(), e.savings().avoidedKwhPerAffectedDay(),
				v.reporting().to(), day -> buildings.tariffOn(v.buildingId(), day),
				day -> !organisation.isWorkingDay(day));
		jdbc.sql("""
				UPDATE verification SET status = 'COMPLETED', completed_at = ?, model_version = ?, result_key = ?,
				       recovery_outcome = ?, savings_status = ?, savings_reason = ?, fault_days_used = ?,
				       fault_excess_kwh_per_day = ?,
				       reporting_excess_kwh_per_day = ?, reporting_ci_low_kwh = ?, reporting_ci_high_kwh = ?,
				       fault_reference_kwh = ?, weather_adjusted = ?, band_share = ?, avoided_kwh = ?,
				       avoided_ci_low_kwh = ?, avoided_ci_high_kwh = ?, avoided_kwh_per_affected_day = ?,
				       estimated_read_share = ?, cv_rmse = ?, nmbe = ?, low_confidence = ?, naive_before_kwh = ?,
				       naive_after_kwh = ?, avoided_eur = ?, avoided_kg_co2 = ?, affected_days_per_year = ?,
				       annual_kwh = ?, annual_eur = ?, annual_kg_co2 = ?, avoided_bootstrap_ci_low_kwh = ?,
				       avoided_bootstrap_ci_high_kwh = ?, ci_scale = ?
				WHERE id = ?
				""").params(utc(clock.instant()), e.modelVersion(), e.resultKey(), e.recoveryOutcome(),
					e.savings().status(), e.savings().reason(), e.savings().faultDaysUsed(), e.fault().meanExcessKwh(),
					e.reporting().meanExcessKwh(), e.reporting().ciLowKwh(), e.reporting().ciHighKwh(),
					e.reporting().faultReferenceKwh(), e.reporting().weatherAdjusted(), e.reporting().bandShare(),
					e.savings().avoidedKwh(), e.savings().ciLowKwh(), e.savings().ciHighKwh(),
					e.savings().avoidedKwhPerAffectedDay(), e.reporting().estimatedReadShare(), e.model().cvRmse(),
					e.model().nmbe(), e.model().lowConfidence(), e.naive().beforeMeanKwh(), e.naive().afterMeanKwh(),
					priced.avoidedEur(), priced.avoidedKgCo2(), priced.affectedDaysPerYear(), priced.annualKwh(),
					priced.annualEur(), priced.annualKgCo2(), e.savings().bootstrapCiLowKwh(),
					e.savings().bootstrapCiHighKwh(), e.savings().ciScale(), v.id())
			.update();
		for (VerificationAnalysed.Day d : e.days()) {
			jdbc.sql("""
					INSERT INTO verification_day (verification_id, day, period, complete, actual_kwh, expected_kwh,
					                              excess_kwh, avoided_kwh)
					VALUES (?, ?, ?, ?, ?, ?, ?, ?)
					""").params(v.id(), d.date(), d.period(), d.complete(), d.actualKwh(), d.expectedKwh(),
						d.excessKwh(), d.avoidedKwh())
				.update();
		}
		boolean extension = "INSUFFICIENT_DATA".equals(e.recoveryOutcome()) && v.extensions() < MAX_EXTENSIONS;
		String previousOutcome = previousOutcome(v.id());
		log.info("Verification of {}: {} / savings {}{}", v.reference(), e.recoveryOutcome(), e.savings().status(),
				extension ? "; reporting period extended" : "");
		events.publishEvent(new VerificationCompleted(v.id(), v.caseId(), v.reference(), v.buildingId(), v.assignee(),
				v.reporting().from(), v.reporting().to(), e.recoveryOutcome(), e.savings().status(),
				e.savings().reason(), e.savings().faultDaysUsed(), e.savings().avoidedKwh(), e.savings().ciLowKwh(), e.savings().ciHighKwh(),
				priced.avoidedEur(), priced.annualKwh(), priced.annualEur(), priced.annualKgCo2(),
				e.model().lowConfidence(), extension, previousOutcome));
		if (extension) {
			extend(v);
		}
	}

	/** The same case and baseline, the reporting period one week longer. */
	private void extend(Scheduled v) {
		Scheduled extended = insert(v.caseId(), v.reference(), v.buildingId(), v.meterId(), v.type(),
				v.firstAffectedDay(),
				v.resolvedAt(), v.baseline(), ReportingPeriods.extended(v.reporting()), v.extensions() + 1, v.assignee(),
				null);
		if (arrived(extended)) {
			start(extended);
		}
	}

	/**
	 * VER-06: revised readings inside a verification's periods (baseline to reporting end) make the case's latest
	 * verification stale if it completed or is running; it is re-run over the same periods. A running job's late
	 * result is then ignored, since its verification is no longer RUNNING.
	 */
	@ApplicationModuleListener
	void on(ReadingsRevised event) {
		for (ReadingsImported.AffectedMeter meter : event.meters()) {
			List<Scheduled> stale = jdbc.sql("""
					SELECT v.* FROM verification v
					WHERE v.building_id = ? AND coalesce(v.baseline_from, v.reporting_from) <= ? AND v.reporting_to >= ?
					  AND (v.meter_id IS NULL OR v.meter_id = ?)
					  AND v.status IN ('COMPLETED', 'RUNNING')
					  AND v.created_at = (SELECT max(created_at) FROM verification w WHERE w.case_id = v.case_id)
					FOR UPDATE
					""").params(meter.buildingId(), meter.lastDay(), meter.firstDay(), meter.meterId())
				.query((rs, n) -> row(rs)).list();
			for (Scheduled v : stale) {
				jdbc.sql("UPDATE verification SET status = 'STALE' WHERE id = ?").param(v.id()).update();
				Scheduled rerun = insert(v.caseId(), v.reference(), v.buildingId(), v.meterId(), v.type(),
						v.firstAffectedDay(),
						v.resolvedAt(), v.baseline(), v.reporting(), v.extensions(), v.assignee(), v.id());
				log.info("Verification of {} is stale after revised readings ({} to {}); re-running", v.reference(),
						meter.firstDay(), meter.lastDay());
				if (arrived(rerun)) {
					start(rerun);
				}
			}
		}
	}

	/** The watchdog gave up on the job (ADR-0005). */
	@ApplicationModuleListener
	void on(AnalysisJobFailed e) {
		jdbc.sql("""
				UPDATE verification SET status = 'FAILED', completed_at = ?, failure_reason = ?
				WHERE job_id = ? AND status = 'RUNNING'
				""").params(utc(clock.instant()), e.reason(), e.jobId()).update();
	}

	// --- Internals -----------------------------------------------------------------------------------

	/**
	 * A data-quality case's meter: recovered if each day of the period has every interval and no data-quality
	 * finding, otherwise the problem recurred. No savings for this type.
	 */
	private void verifyMeter(Scheduled s) {
		Set<LocalDate> findings = data.findingDays(s.meterId(), s.reporting().from(), s.reporting().to());
		Map<Instant, HourlyConsumption> readings = data.hourlyConsumption(List.of(s.meterId()),
				DublinTime.startOfDay(s.reporting().from()), DublinTime.startOfDay(s.reporting().to().plusDays(1)));
		Map<LocalDate, Integer> present = readings.entrySet().stream().collect(Collectors.groupingBy(
				e -> DublinTime.localDate(e.getKey()), Collectors.summingInt(e -> e.getValue().intervalsPresent())));
		long clean = s.reporting().from().datesUntil(s.reporting().to().plusDays(1))
			.filter(day -> !findings.contains(day)
					&& present.getOrDefault(day, 0) == DublinTime.intervalsInDay(day, Duration.ofMinutes(30)))
			.count();
		long days = s.reporting().to().toEpochDay() - s.reporting().from().toEpochDay() + 1;
		String outcome = clean == days ? "RECOVERED" : "NOT_RECOVERED";
		jdbc.sql("""
				UPDATE verification SET status = 'COMPLETED', requested_at = ?, completed_at = ?, recovery_outcome = ?,
				       savings_status = 'NOT_ESTIMABLE', savings_reason = 'NOT_APPLICABLE', fault_days_used = 0
				WHERE id = ?
				""").params(utc(clock.instant()), utc(clock.instant()), outcome, s.id()).update();
		log.info("Meter verification of {}: {} of {} days clean, {}", s.reference(), clean, days, outcome);
		events.publishEvent(new VerificationCompleted(s.id(), s.caseId(), s.reference(), s.buildingId(), s.assignee(),
				s.reporting().from(), s.reporting().to(), outcome, "NOT_ESTIMABLE", "NOT_APPLICABLE", 0, null, null, null, null, null,
				null, null, false, false, previousOutcome(s.id())));
	}

	private String previousOutcome(UUID verificationId) {
		return jdbc.sql("""
				SELECT p.recovery_outcome FROM verification v JOIN verification p ON p.id = v.supersedes WHERE v.id = ?
				""").param(verificationId).query(String.class).optional().orElse(null);
	}

	/** A new SCHEDULED verification, with its own id and bootstrap seed. */
	private Scheduled insert(UUID caseId, String reference, UUID buildingId, UUID meterId, String type,
			LocalDate firstAffectedDay, Instant resolvedAt, Period baseline, Period reporting, int extensions,
			String assignee, UUID supersedes) {
		UUID id = Uuids.v7();
		long seed = id.getLeastSignificantBits() & Long.MAX_VALUE;
		jdbc.sql("""
				INSERT INTO verification (id, case_id, case_reference, building_id, case_type, first_affected_day,
				                          resolved_at, baseline_from, baseline_to, reporting_from, reporting_to,
				                          extensions, status, seed, created_at, assignee_subject, supersedes, meter_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SCHEDULED', ?, ?, ?, ?, ?)
				""").params(id, caseId, reference, buildingId, type, firstAffectedDay, utc(resolvedAt),
					baseline == null ? null : baseline.from(), baseline == null ? null : baseline.to(), reporting.from(),
					reporting.to(), extensions, seed, utc(clock.instant()), assignee, supersedes, meterId)
			.update();
		return new Scheduled(id, caseId, reference, buildingId, meterId, type, firstAffectedDay, resolvedAt, baseline,
				reporting, seed, extensions, assignee);
	}

	private List<Scheduled> scheduled(UUID buildingId, LocalDate importedUpTo) {
		return jdbc.sql("""
				SELECT * FROM verification WHERE status = 'SCHEDULED' AND building_id = ? AND reporting_to <= ?
				FOR UPDATE SKIP LOCKED
				""").params(buildingId, importedUpTo).query((rs, n) -> row(rs)).list();
	}

	/** Has the last day of the reporting period arrived for every meter of the building? */
	private boolean arrived(Scheduled s) {
		if (s.onMeter()) { // any reading of its last day: a meter that still drops intervals is the problem itself
			LocalDate last = s.reporting().to();
			return !data.hourlyConsumption(List.of(s.meterId()), DublinTime.startOfDay(last),
					DublinTime.startOfDay(last.plusDays(1))).isEmpty();
		}
		var building = buildings.building(s.buildingId()).orElseThrow();
		if (building.meterIds().isEmpty()) {
			return false;
		}
		LocalDate last = s.reporting().to();
		Instant start = DublinTime.startOfDay(last);
		Instant end = DublinTime.startOfDay(last.plusDays(1));
		int present = data.hourlyConsumption(building.meterIds(), start, end).values().stream()
			.mapToInt(HourlyConsumption::intervalsPresent).sum();
		int expected = building.meterIds().size() * DublinTime.intervalsInDay(last, Duration.ofMinutes(30));
		return present >= ARRIVED_SHARE * expected;
	}

	private void start(Scheduled s) {
		if (s.onMeter()) {
			verifyMeter(s);
			return;
		}
		UUID jobId = jobs.request(new VerificationJobs.Spec(s.buildingId(), s.reference(), s.type(),
				s.baseline().from(), s.baseline().to(), s.firstAffectedDay(), s.resolvedAt(), s.reporting().from(),
				s.reporting().to(), s.seed()));
		jdbc.sql("UPDATE verification SET status = 'RUNNING', job_id = ?, requested_at = ? WHERE id = ?")
			.params(jobId, utc(clock.instant()), s.id()).update();
		log.info("Verification of {} requested as job {}", s.reference(), jobId);
	}

	private static Scheduled row(java.sql.ResultSet rs) throws java.sql.SQLException {
		LocalDate baselineFrom = rs.getObject("baseline_from", LocalDate.class);
		return new Scheduled(rs.getObject("id", UUID.class), rs.getObject("case_id", UUID.class),
				rs.getString("case_reference"), rs.getObject("building_id", UUID.class),
				rs.getObject("meter_id", UUID.class), rs.getString("case_type"),
				rs.getObject("first_affected_day", LocalDate.class),
				rs.getObject("resolved_at", OffsetDateTime.class).toInstant(),
				baselineFrom == null ? null : new Period(baselineFrom, rs.getObject("baseline_to", LocalDate.class)),
				new Period(rs.getObject("reporting_from", LocalDate.class),
						rs.getObject("reporting_to", LocalDate.class)),
				rs.getLong("seed"), rs.getInt("extensions"), rs.getString("assignee_subject"));
	}

	private static OffsetDateTime utc(Instant t) {
		return t.atOffset(ZoneOffset.UTC);
	}
}
