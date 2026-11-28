package io.github.cgsaxto.energyops.verification.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.analysis.AnalysisJobFailed;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.verification.VerificationTestSupport;
import io.github.cgsaxto.energyops.analysis.VerificationAnalysed;
import io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * VER-01 through the real case flow: Aoife resolves on Thu 8 Oct 2026 14:10, the reporting period is 9-22 Oct,
 * and the verification runs once 22 Oct has arrived for every meter. The analytics side is replaced by publishing
 * its result event (VerificationJobIT covers the pipeline itself).
 */
class VerificationIT extends VerificationTestSupport {

	@Autowired
	VerificationService verifications;

	@Test
	void resolvingSchedulesTheBaselineAndReportingPeriods() throws Exception {
		Fixture f = resolvedCase("VFA-01", "10000001080");

		Map<String, Object> v = verification(f.building());
		assertThat(v.get("status")).isEqualTo("SCHEDULED");
		assertThat(v.get("case_reference")).isEqualTo(f.reference());
		assertThat(v.get("job_id")).isNull();
		assertThat(v.get("first_affected_day").toString()).isEqualTo("2026-10-03");
		assertThat(v.get("baseline_from").toString()).isEqualTo("2026-08-08");
		assertThat(v.get("baseline_to").toString()).isEqualTo("2026-10-02");
		assertThat(v.get("reporting_from").toString()).isEqualTo("2026-10-09");
		assertThat(v.get("reporting_to").toString()).isEqualTo("2026-10-22");
		assertThat((Long) v.get("seed")).isNotNegative();
	}

	@Test
	void itRunsOnlyOnceTheReportingPeriodsLastDayHasArrived() throws Exception {
		Fixture f = resolvedCase("VFB-01", "10000001081");

		importDay(f, REPORTING_END.minusDays(1), 48);
		importDay(f, REPORTING_END, 20); // the last day, only partly delivered
		Thread.sleep(1500);
		assertThat(verification(f.building()).get("status")).isEqualTo("SCHEDULED");

		importDay(f, REPORTING_END, 48);

		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");
		assertThat(jdbc.sql("SELECT kind FROM analysis_job WHERE id = ?").param(job).query(String.class).single())
			.isEqualTo("VERIFICATION");
	}

	@Test
	void aCaseResolvedAfterItsDataArrivedIsVerifiedStraightAway() throws Exception {
		Fixture f = openCase("VFC-01", "10000001082");
		importDay(f, REPORTING_END, 48);

		resolve(f);

		assertThat(verification(f.building()).get("status")).isEqualTo("RUNNING");
	}

	@Test
	void theAnalysisResultCompletesTheVerification() throws Exception {
		Fixture f = resolvedCase("VFD-01", "10000001083");
		importDay(f, REPORTING_END, 48);
		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");

		publish(result(job));

		await(() -> "COMPLETED".equals(verification(f.building()).get("status")), "the result");
		Map<String, Object> v = verification(f.building());
		assertThat(v.get("recovery_outcome")).isEqualTo("RECOVERED");
		assertThat(v.get("savings_status")).isEqualTo("INDICATIVE");
		assertThat(v.get("savings_reason")).isNull();
		assertThat((BigDecimal) v.get("avoided_kwh")).isEqualByComparingTo("706.834");
		assertThat((BigDecimal) v.get("fault_excess_kwh_per_day")).isEqualByComparingTo("167.674");
		assertThat(v.get("weather_adjusted")).isEqualTo(false);
		assertThat(v.get("completed_at")).isNotNull();
	}

	@Test
	void anEstimatedSavingKeepsTheCalibratedIntervalTheBootstrapOneAndTheScale() throws Exception {
		Fixture f = resolvedCase("VFR-01", "10000001097");
		importDay(f, REPORTING_END, 48);
		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");
		VerificationAnalysed indicative = result(job);
		// Galway-like figures: bootstrap 470-490 around 478.6, half-widths times 2.099 (docs/analytics.md §4.3).
		publish(new VerificationAnalysed(indicative.jobId(), indicative.resultKey(), indicative.modelVersion(),
				indicative.seed(), indicative.model(), indicative.recoveryOutcome(), indicative.fault(),
				indicative.reporting(),
				new VerificationAnalysed.Savings("ESTIMATED", null, 6, 3, false, new BigDecimal("478.584"),
						new BigDecimal("459.116"), new BigDecimal("502.051"), new BigDecimal("119.646"),
						new BigDecimal("469.309"), new BigDecimal("489.765"), new BigDecimal("2.099")),
				indicative.naive(), indicative.days()));

		await(() -> "COMPLETED".equals(verification(f.building()).get("status")), "the result");
		Map<String, Object> v = verification(f.building());
		assertThat(v.get("savings_status")).isEqualTo("ESTIMATED");
		assertThat((BigDecimal) v.get("avoided_ci_low_kwh")).isEqualByComparingTo("459.116");
		assertThat((BigDecimal) v.get("avoided_ci_high_kwh")).isEqualByComparingTo("502.051");
		assertThat((BigDecimal) v.get("avoided_bootstrap_ci_low_kwh")).isEqualByComparingTo("469.309");
		assertThat((BigDecimal) v.get("avoided_bootstrap_ci_high_kwh")).isEqualByComparingTo("489.765");
		assertThat((BigDecimal) v.get("ci_scale")).isEqualByComparingTo("2.099");
	}

	@Test
	void aJobTheWatchdogGaveUpOnFailsTheVerification() throws Exception {
		Fixture f = resolvedCase("VFE-01", "10000001084");
		importDay(f, REPORTING_END, 48);
		await(() -> "RUNNING".equals(verification(f.building()).get("status")), "the verification to start");
		UUID job = (UUID) verification(f.building()).get("job_id");

		publish(new AnalysisJobFailed(job, f.building(), "No result after 3 requests"));

		await(() -> "FAILED".equals(verification(f.building()).get("status")), "the failure");
		assertThat(verification(f.building()).get("failure_reason")).isEqualTo("No result after 3 requests");
	}

	@Test
	void verificationsWaitingTooLongRunWithWhateverDataThereIs() throws Exception {
		Fixture f = resolvedCase("VFF-01", "10000001085"); // nothing of 9-22 Oct is ever imported

		verifications.runOverdue(REPORTING_END.plusDays(2), OverdueVerifications.GRACE_DAYS);
		assertThat(verification(f.building()).get("status")).isEqualTo("SCHEDULED"); // still within the grace days

		verifications.runOverdue(REPORTING_END.plusDays(4), OverdueVerifications.GRACE_DAYS);
		assertThat(verification(f.building()).get("status")).isEqualTo("RUNNING");
	}

	// --- Data-quality cases: 7 clean days on their meter ---------------------------------------------

	@Test
	void aDataQualityCaseIsVerifiedOnItsMeterWithoutAnAnalysisJob() throws Exception {
		Fixture f = resolvedDataQualityCase("VFG-01", "10000001086");

		Map<String, Object> v = verification(f.building());
		assertThat(v.get("case_type")).isEqualTo("DATA_QUALITY");
		assertThat(v.get("meter_id")).isNotNull();
		assertThat(v.get("baseline_from")).isNull();
		assertThat(v.get("reporting_from").toString()).isEqualTo("2026-10-15");
		assertThat(v.get("reporting_to").toString()).isEqualTo("2026-10-21"); // 7 days

		importDays(f, LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 21));

		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");
		v = verification(f.building());
		assertThat(v.get("recovery_outcome")).isEqualTo("RECOVERED");
		assertThat(v.get("savings_status")).isEqualTo("NOT_ESTIMABLE");
		assertThat(v.get("savings_reason")).isEqualTo("NOT_APPLICABLE");
		assertThat(v.get("job_id")).isNull();
	}

	@Test
	void aGapThatRecursReopensTheDataQualityCase() throws Exception {
		Fixture f = resolvedDataQualityCase("VFO-01", "10000001094");

		importDays(f, LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 17));
		importDay(f, LocalDate.of(2026, 10, 18), 30); // the meter drops intervals again
		importDays(f, LocalDate.of(2026, 10, 19), LocalDate.of(2026, 10, 21));

		await(() -> "INVESTIGATING".equals(caseRow(f).get("state")), "the case to reopen");
		assertThat(verification(f.building()).get("recovery_outcome")).isEqualTo("NOT_RECOVERED");
		assertThat(caseRow(f).get("reopen_count")).isEqualTo(1);
	}

	@Test
	void aFindingOnACompleteDayAlsoMeansTheProblemRecurred() throws Exception {
		Fixture f = resolvedDataQualityCase("VFQ-01", "10000001096");
		importDays(f, LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 20));
		// Every interval of 19 Oct arrived, but a check flagged it (e.g. a flatline): not clean.
		jdbc.sql("""
				INSERT INTO data_quality_finding (id, meter_id, type, day, detail, first_batch_id)
				SELECT gen_random_uuid(), m.id, 'FLATLINE', DATE '2026-10-19', '{}', b.id
				FROM meter m, import_batch b WHERE m.mprn = ? ORDER BY b.received_at LIMIT 1
				""").param(f.mprn()).update();

		importDays(f, LocalDate.of(2026, 10, 21), LocalDate.of(2026, 10, 21));

		await(() -> "INVESTIGATING".equals(caseRow(f).get("state")), "the case to reopen");
	}

	@Test
	void aMeterThatStaysSilentIsNotRecovered() throws Exception {
		Fixture f = resolvedDataQualityCase("VFP-01", "10000001095");

		verifications.runOverdue(LocalDate.of(2026, 10, 25), OverdueVerifications.GRACE_DAYS);

		await(() -> "INVESTIGATING".equals(caseRow(f).get("state")), "the case to reopen");
	}

	private Fixture resolvedDataQualityCase(String code, String mprn) throws Exception {
		UUID building = building(code, mprn);
		UUID meter = jdbc.sql("SELECT id FROM meter WHERE mprn = ?").param(mprn).query(UUID.class).single();
		publish(new DataQualityIssueFound(UUID.randomUUID(), meter, building, "MISSING_INTERVALS",
				LocalDate.of(2026, 10, 13), null));
		String reference = awaitCase(building);
		String manager = userToken("energy.manager"); // data-quality cases go to the energy manager
		assertThat(post(reference, "acknowledge", manager, etag(reference, manager), null).statusCode()).isEqualTo(200);
		HttpResponse<String> resolved = post(reference, "resolve", manager, etag(reference, manager), """
				{"rootCause":"METER_OR_DATA","actionTaken":"Meter reset","resolvedAt":"2026-10-14T10:00:00Z"}
				""");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
		return new Fixture(building, mprn, reference);
	}

	private void importDays(Fixture f, LocalDate from, LocalDate to) {
		HttpResponse<String> response = upload("/api/v1/imports", ingestionToken("readings:write"),
				f.mprn() + "-" + from + "-" + to + ".csv",
				SyntheticHdf.file(SyntheticHdf.lines(f.mprn(), from, to, "kW", false)), Map.of());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
		imports.processPending();
	}

	// --- Results move the case (VER-04) ------------------------------------------------------------

	@Test
	void recoveredVerifiesTheCaseAndPricesTheSavingWithTheTariffOfEachDay() throws Exception {
		Fixture f = resolvedCase("VFH-01", "10000001087");
		postJson("/api/v1/buildings/VFH-01/tariffs", userToken("energy.manager"),
				"{\"validFrom\":\"2026-01-01\",\"dayRateEurPerKwh\":0.25,\"nightRateEurPerKwh\":0.15}");
		postJson("/api/v1/buildings/VFH-01/tariffs", userToken("energy.manager"),
				"{\"validFrom\":\"2026-10-15\",\"dayRateEurPerKwh\":0.30,\"nightRateEurPerKwh\":0.18}");
		UUID job = running(f, REPORTING_END);

		publish(result(job, "RECOVERED", verifiedDays()));

		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");
		Map<String, Object> v = verification(f.building());
		assertThat((BigDecimal) v.get("avoided_eur")).isEqualByComparingTo("187.00"); // 340 x 0.25 + 340 x 0.30
		assertThat((BigDecimal) v.get("annual_kwh")).isEqualByComparingTo("19210.0");
		assertThat((BigDecimal) v.get("annual_eur")).isEqualByComparingTo("5763.00"); // at the latest tariff
		assertThat(history(f)).endsWith("RESOLVE", "VERIFY");

		JsonNode detail = JSON.readTree(get("/api/v1/cases/" + f.reference(), userToken("fm.cork")).body());
		JsonNode shown = detail.get("verifications").get(0);
		assertThat(shown.get("recoveryOutcome").asString()).isEqualTo("RECOVERED");
		assertThat(shown.get("savingsStatus").asString()).isEqualTo("INDICATIVE");
		assertThat(shown.get("annualEur").decimalValue()).isEqualByComparingTo("5763.00");
		// The before/after chart's days: the verification's own actual and baseline, fault period first.
		JsonNode days = shown.get("days");
		assertThat(days).hasSize(6);
		assertThat(days.get(0).get("date").asString()).isEqualTo("2026-10-03");
		assertThat(days.get(0).get("period").asString()).isEqualTo("FAULT");
		assertThat(days.get(0).get("actualKwh").decimalValue()).isEqualByComparingTo("232.5");
		assertThat(days.get(0).get("expectedKwh").decimalValue()).isEqualByComparingTo("64.8");
		assertThat(days.get(0).get("avoidedKwh").isNull()).isTrue();
		assertThat(days.get(5).get("date").asString()).isEqualTo("2026-10-18");
		assertThat(days.get(5).get("period").asString()).isEqualTo("REPORTING");
		assertThat(days.get(5).get("avoidedKwh").decimalValue()).isEqualByComparingTo("170");

		await(() -> notifications(f.reference()).size() == 2, "result emails");
		assertThat(notifications(f.reference())).containsExactlyInAnyOrder("0192a000-0000-7000-8000-000000020003",
				"0192a000-0000-7000-8000-000000020001"); // Aoife and the energy manager
	}

	@Test
	void theOverviewCountsAVerifiedCaseAndKeepsIndicativeSavingsApartFromEstimated() throws Exception {
		Fixture f = resolvedCase("VFS-01", "10000001099");
		postJson("/api/v1/buildings/VFS-01/tariffs", userToken("energy.manager"),
				"{\"validFrom\":\"2026-01-01\",\"dayRateEurPerKwh\":0.25,\"nightRateEurPerKwh\":0.15}");
		publish(result(running(f, REPORTING_END), "RECOVERED", verifiedDays()));
		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");

		JsonNode overview = JSON.readTree(
				get("/api/v1/overview?from=2026-10-01&to=2026-10-31", userToken("energy.manager")).body());
		JsonNode b = overview.get("buildings").valueStream().filter(n -> n.get("code").asString().equals("VFS-01"))
			.findFirst().orElseThrow();
		assertThat(b.get("verifiedCases").asInt()).isOne();
		assertThat(b.get("openCases").get("total").asInt()).isZero();
		assertThat(b.get("savings").get("indicative").get("cases").asInt()).isOne();
		assertThat(b.get("savings").get("indicative").get("annualKwh").decimalValue()).isEqualByComparingTo("19210.0");
		assertThat(b.get("savings").get("indicative").get("annualEur").decimalValue()).isEqualByComparingTo("4802.50");
		assertThat(b.get("savings").get("estimated").get("cases").asInt()).isZero(); // never added together
		assertThat(b.get("consumption").get("daysWithReadings").asInt()).isPositive();
		assertThat(overview.get("totals").get("verifiedCases").asInt()).isPositive();

		// Building-scoped: Niamh isn't assigned to it.
		JsonNode niamh = JSON.readTree(get("/api/v1/overview", userToken("fm.galway")).body());
		assertThat(niamh.get("buildings").valueStream().map(n -> n.get("code").asString())).doesNotContain("VFS-01");
		// Without dates: the 30 days up to the latest reading.
		LocalDate to = LocalDate.parse(niamh.get("to").asString());
		assertThat(LocalDate.parse(niamh.get("from").asString())).isEqualTo(to.minusDays(29));
	}

	@Test
	void notRecoveredReopensTheCase() throws Exception {
		Fixture f = resolvedCase("VFI-01", "10000001088");
		UUID job = running(f, REPORTING_END);

		publish(result(job, "NOT_RECOVERED", List.of()));

		await(() -> "INVESTIGATING".equals(caseRow(f).get("state")), "the case to reopen");
		assertThat(caseRow(f).get("reopen_count")).isEqualTo(1);
		assertThat(history(f)).endsWith("RESOLVE", "REOPEN");
		// docs/analytics.md §4.3: no saving while the fault persists, so nothing is priced or annualised.
		Map<String, Object> v = verification(f.building());
		assertThat(v.get("savings_status")).isEqualTo("NOT_ESTIMABLE");
		assertThat(v.get("savings_reason")).isEqualTo("FAULT_NOT_RECOVERED");
		assertThat(v.get("avoided_eur")).isNull();
		assertThat(v.get("annual_kwh")).isNull();
	}

	@Test
	void insufficientDataExtendsTheReportingPeriodTwiceThenStops() throws Exception {
		Fixture f = resolvedCase("VFJ-01", "10000001089");

		publish(result(running(f, REPORTING_END), "INSUFFICIENT_DATA", List.of()));
		await(() -> scheduledUntil(f).equals(List.of("2026-10-29")), "a first extension");
		assertThat(caseRow(f).get("state")).isEqualTo("MONITORING");
		assertThat(caseRow(f).get("extensions")).isEqualTo(1);

		publish(result(running(f, LocalDate.of(2026, 10, 29)), "INSUFFICIENT_DATA", List.of()));
		await(() -> scheduledUntil(f).equals(List.of("2026-11-05")), "a second extension");

		publish(result(running(f, LocalDate.of(2026, 11, 5)), "INSUFFICIENT_DATA", List.of()));
		await(() -> history(f).contains("EXTENSIONS_EXHAUSTED"), "the extensions to run out");
		assertThat(scheduledUntil(f)).isEmpty(); // no third extension
		assertThat(caseRow(f).get("extensions")).isEqualTo(2);
		assertThat(caseRow(f).get("state")).isEqualTo("MONITORING"); // for the energy manager to close as unverified
		assertThat(jdbc.sql("SELECT extensions FROM verification WHERE building_id = ? ORDER BY created_at")
			.param(f.building()).query(Integer.class).list()).containsExactly(0, 1, 2);
	}

	// --- Revised readings (VER-06) ------------------------------------------------------------------

	@Test
	void revisedReadingsReRunAVerifiedCaseWhichIsReopenedIfItNoLongerRecovered() throws Exception {
		Fixture f = resolvedCase("VFK-01", "10000001090");
		importDay(f, LocalDate.of(2026, 10, 17), 48);
		UUID first = running(f, REPORTING_END);
		publish(result(first, "RECOVERED", List.of()));
		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");

		reviseDay(f, LocalDate.of(2026, 10, 17)); // a reporting day's effective readings change

		await(() -> statuses(f).equals(List.of("STALE", "RUNNING")), "a re-run");
		assertThat(statuses(f)).containsExactly("STALE", "RUNNING");
		UUID rerun = runningJob(f);
		assertThat(rerun).isNotEqualTo(first);

		publish(result(rerun, "NOT_RECOVERED", List.of()));

		await(() -> "INVESTIGATING".equals(caseRow(f).get("state")), "the case to reopen");
		assertThat(caseRow(f).get("reopen_count")).isEqualTo(1);
		assertThat(history(f)).endsWith("VERIFY", "REOPEN");
	}

	@Test
	void aRunningVerificationsLateResultIsIgnoredOnceRevisedReadingsMadeItStale() throws Exception {
		Fixture f = resolvedCase("VFL-01", "10000001091");
		importDay(f, LocalDate.of(2026, 10, 10), 48);
		UUID first = running(f, REPORTING_END);

		reviseDay(f, LocalDate.of(2026, 10, 10));
		await(() -> statuses(f).equals(List.of("STALE", "RUNNING")), "a re-run");
		publish(result(first, "NOT_RECOVERED", List.of())); // the stale job's result arrives after all
		Thread.sleep(1500);

		assertThat(statuses(f)).containsExactly("STALE", "RUNNING");
		assertThat(caseRow(f).get("state")).isEqualTo("MONITORING");
	}

	@Test
	void revisionsOutsideTheVerifiedPeriodsChangeNothing() throws Exception {
		Fixture f = resolvedCase("VFM-01", "10000001092");
		importDay(f, LocalDate.of(2026, 11, 10), 48);
		publish(result(running(f, REPORTING_END), "RECOVERED", List.of()));
		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");

		reviseDay(f, LocalDate.of(2026, 11, 10)); // after the reporting period
		Thread.sleep(1500);

		assertThat(statuses(f)).containsExactly("COMPLETED");
	}

	@Test
	void aClosedCaseStaysClosedWhenAReRunNoLongerRecovers() throws Exception {
		Fixture f = resolvedCase("VFN-01", "10000001093");
		importDay(f, LocalDate.of(2026, 10, 18), 48);
		publish(result(running(f, REPORTING_END), "RECOVERED", List.of()));
		await(() -> "VERIFIED".equals(caseRow(f).get("state")), "the case to be verified");
		String manager = userToken("energy.manager");
		assertThat(post(f.reference(), "close", manager, etag(f.reference(), manager), null).statusCode()).isEqualTo(200);

		reviseDay(f, LocalDate.of(2026, 10, 18));
		await(() -> statuses(f).contains("RUNNING"), "a re-run");
		publish(result(runningJob(f), "NOT_RECOVERED", List.of()));
		await(() -> statuses(f).equals(List.of("STALE", "COMPLETED")), "the re-run's result");

		assertThat(caseRow(f).get("state")).isEqualTo("CLOSED");
	}

}
