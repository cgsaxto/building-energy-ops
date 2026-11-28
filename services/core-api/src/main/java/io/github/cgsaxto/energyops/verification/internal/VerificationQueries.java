package io.github.cgsaxto.energyops.verification.internal;

import java.time.LocalDate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.verification.VerificationResults;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class VerificationQueries implements VerificationResults {

	private final JdbcClient jdbc;

	VerificationQueries(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public List<Summary> forCase(UUID caseId) {
		Map<UUID, List<Day>> days = new HashMap<>();
		jdbc.sql("""
				SELECT d.* FROM verification_day d JOIN verification v ON v.id = d.verification_id
				WHERE v.case_id = ? ORDER BY d.verification_id, d.day
				""").param(caseId)
			.query((rs, n) -> Map.entry(rs.getObject("verification_id", UUID.class), day(rs)))
			.list().forEach(e -> days.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue()));
		return jdbc.sql("SELECT * FROM verification WHERE case_id = ? ORDER BY created_at DESC, id DESC").param(caseId)
			.query(VerificationQueries::summary)
			.list().stream()
			.map(s -> withDays(s, days.getOrDefault(s.id(), List.of())))
			.toList();
	}

	/** Analysed: it has an analysis job, which meter and deferred verifications don't. */
	private static final String REPORTABLE = "status IN ('COMPLETED', 'STALE') AND job_id IS NOT NULL "
			+ "AND completed_at IS NOT NULL";

	@Override
	public Optional<ReportData> forReport(UUID verificationId) {
		return jdbc.sql("SELECT * FROM verification WHERE id = ? AND " + REPORTABLE).param(verificationId)
			.query((rs, n) -> new ReportData(withDays(summary(rs, n), days(verificationId)),
					rs.getObject("case_id", UUID.class), rs.getObject("building_id", UUID.class),
					rs.getObject("first_affected_day", LocalDate.class), rs.getObject("baseline_from", LocalDate.class),
					rs.getObject("baseline_to", LocalDate.class), rs.getString("model_version"),
					(Integer) rs.getObject("affected_days_per_year"), rs.getString("assignee_subject")))
			.optional();
	}

	@Override
	public List<UUID> completedSince(Instant since) {
		return jdbc.sql("SELECT id FROM verification WHERE " + REPORTABLE + " AND completed_at >= ? ORDER BY completed_at, id")
			.param(OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
			.query(UUID.class)
			.list();
	}

	private List<Day> days(UUID verificationId) {
		return jdbc.sql("SELECT * FROM verification_day WHERE verification_id = ? ORDER BY day").param(verificationId)
			.query((rs, n) -> day(rs))
			.list();
	}

	private static Day day(ResultSet rs) throws SQLException {
		return new Day(rs.getObject("day", LocalDate.class), rs.getString("period"), rs.getBoolean("complete"),
				rs.getBigDecimal("actual_kwh"), rs.getBigDecimal("expected_kwh"), rs.getBigDecimal("excess_kwh"),
				rs.getBigDecimal("avoided_kwh"));
	}

	private static Summary withDays(Summary s, List<Day> days) {
		return new Summary(s.id(), s.status(), s.reportingFrom(), s.reportingTo(), s.extensions(), s.completedAt(),
				s.recoveryOutcome(), s.savingsStatus(), s.savingsReason(), s.faultDaysUsed(), s.faultExcessKwhPerDay(),
				s.reportingExcessKwhPerDay(), s.reportingCiLowKwh(), s.reportingCiHighKwh(), s.bandShare(),
				s.weatherAdjusted(), s.avoidedKwh(), s.avoidedCiLowKwh(), s.avoidedCiHighKwh(), s.avoidedEur(),
				s.avoidedKgCo2(), s.annualKwh(), s.annualEur(), s.annualKgCo2(), s.estimatedReadShare(), s.cvRmse(),
				s.nmbe(), s.lowConfidence(), s.naiveBeforeKwh(), s.naiveAfterKwh(), s.failureReason(),
				s.avoidedBootstrapCiLowKwh(), s.avoidedBootstrapCiHighKwh(), s.ciScale(), s.deferralReason(),
				List.copyOf(days));
	}

	@Override
	public Map<UUID, Summary> latestCompleted(Collection<UUID> caseIds) {
		if (caseIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, Summary> latest = new HashMap<>();
		jdbc.sql("""
				SELECT DISTINCT ON (case_id) * FROM verification
				WHERE case_id = ANY(?) AND status = 'COMPLETED'
				ORDER BY case_id, created_at DESC, id DESC
				""").param(caseIds.toArray(UUID[]::new))
			.query((rs, n) -> Map.entry(rs.getObject("case_id", UUID.class), summary(rs, n)))
			.list().forEach(e -> latest.put(e.getKey(), e.getValue()));
		return latest;
	}

	private static Summary summary(ResultSet rs, int n) throws SQLException {
		OffsetDateTime completed = rs.getObject("completed_at", OffsetDateTime.class);
		return new Summary(rs.getObject("id", UUID.class), rs.getString("status"),
				rs.getObject("reporting_from", LocalDate.class), rs.getObject("reporting_to", LocalDate.class),
				rs.getInt("extensions"), completed == null ? null : completed.toInstant(),
				rs.getString("recovery_outcome"), rs.getString("savings_status"), rs.getString("savings_reason"),
				(Integer) rs.getObject("fault_days_used"), rs.getBigDecimal("fault_excess_kwh_per_day"),
				rs.getBigDecimal("reporting_excess_kwh_per_day"), rs.getBigDecimal("reporting_ci_low_kwh"),
				rs.getBigDecimal("reporting_ci_high_kwh"), rs.getBigDecimal("band_share"),
				(Boolean) rs.getObject("weather_adjusted"), rs.getBigDecimal("avoided_kwh"),
				rs.getBigDecimal("avoided_ci_low_kwh"), rs.getBigDecimal("avoided_ci_high_kwh"),
				rs.getBigDecimal("avoided_eur"), rs.getBigDecimal("avoided_kg_co2"),
				rs.getBigDecimal("annual_kwh"), rs.getBigDecimal("annual_eur"),
				rs.getBigDecimal("annual_kg_co2"), rs.getBigDecimal("estimated_read_share"),
				rs.getBigDecimal("cv_rmse"), rs.getBigDecimal("nmbe"), (Boolean) rs.getObject("low_confidence"),
				rs.getBigDecimal("naive_before_kwh"), rs.getBigDecimal("naive_after_kwh"),
				rs.getString("failure_reason"), rs.getBigDecimal("avoided_bootstrap_ci_low_kwh"),
				rs.getBigDecimal("avoided_bootstrap_ci_high_kwh"), rs.getBigDecimal("ci_scale"),
				rs.getString("deferral_reason"), List.of());
	}
}

