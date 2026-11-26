package io.github.cgsaxto.energyops.cases.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation.Kind;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnomalyCaseTests {

	static final OrganisationCalendar CALENDAR = OrganisationCalendar.irish();

	static final Instant MON_5_OCT_0630 = Instant.parse("2026-10-05T05:30:00Z"); // 06:30 IST

	static final Actor SYSTEM = Actor.SYSTEM;

	static final Actor MANAGER = Actor.user("em", true, false);

	static final Actor AOIFE = Actor.user("aoife", false, true);

	@Test
	void openingSetsTheSlaFromTheDublinDate() {
		// 00:30 IST on Monday is still Sunday in UTC: the opening day is Monday.
		AnomalyCase.Opened opened = AnomalyCase.open(UUID.randomUUID(), "EN-2026-0001", UUID.randomUUID(), null,
				CaseType.NON_WORKING_DAY_HIGH_USAGE, Severity.HIGH, Instant.parse("2026-10-04T23:30:00Z"), CALENDAR,
				Map.of("candidate", "c1"));

		AnomalyCase.Snapshot s = opened.anomalyCase().snapshot();
		assertThat(s.state()).isEqualTo(CaseState.OPEN);
		assertThat(s.acknowledgeBy()).isEqualTo(LocalDate.of(2026, 10, 6));
		assertThat(s.resolveBy()).isEqualTo(LocalDate.of(2026, 10, 12));
		assertThat(opened.change()).isEqualTo(new CaseChange("OPENED", null, CaseState.OPEN, null,
				Map.of("candidate", "c1", "severity", "HIGH")));
	}

	@Test
	void subjectMatchesTheType() {
		assertThatIllegalArgumentException().isThrownBy(() -> AnomalyCase.open(UUID.randomUUID(), "r",
				UUID.randomUUID(), null, CaseType.DATA_QUALITY, Severity.LOW, MON_5_OCT_0630, CALENDAR, Map.of()));
		assertThatIllegalArgumentException().isThrownBy(() -> AnomalyCase.open(UUID.randomUUID(), "r",
				UUID.randomUUID(), UUID.randomUUID(), CaseType.NON_WORKING_DAY_HIGH_USAGE, Severity.LOW,
				MON_5_OCT_0630, CALENDAR, Map.of()));
	}

	@Test
	void theHappyPathOfTheDemo() {
		AnomalyCase c = opened();
		c.assign("aoife", SYSTEM);
		c.acknowledge(AOIFE, Instant.parse("2026-10-06T08:00:00Z"));
		CaseChange resolved = c.resolve(AOIFE, RootCause.HVAC_SCHEDULE, null, "Restored setback",
				Instant.parse("2026-10-08T13:10:00Z"), Instant.parse("2026-10-08T13:15:00Z"));
		c.recordRecovery(RecoveryOutcome.RECOVERED, LocalDate.of(2026, 10, 23), CALENDAR);
		c.close(MANAGER);

		AnomalyCase.Snapshot s = c.snapshot();
		assertThat(s.state()).isEqualTo(CaseState.CLOSED);
		assertThat(s.assignee()).isEqualTo("aoife");
		assertThat(s.acknowledgedAt()).isEqualTo(Instant.parse("2026-10-06T08:00:00Z"));
		assertThat(s.rootCause()).isEqualTo(RootCause.HVAC_SCHEDULE);
		assertThat(s.actionTaken()).isEqualTo("Restored setback");
		assertThat(resolved.from()).isEqualTo(CaseState.INVESTIGATING);
		assertThat(resolved.to()).isEqualTo(CaseState.MONITORING);
		assertThat(resolved.subject()).isEqualTo("aoife");
	}

	@Test
	void resolutionNeedsACauseAnActionAndAPastTime() {
		Instant now = Instant.parse("2026-10-08T13:15:00Z");
		AnomalyCase c = investigating();
		invalid(() -> c.resolve(AOIFE, null, null, "x", now, now));
		invalid(() -> c.resolve(AOIFE, RootCause.OTHER, " ", "x", now, now));
		invalid(() -> c.resolve(AOIFE, RootCause.HVAC_FAULT, null, " ", now, now));
		invalid(() -> c.resolve(AOIFE, RootCause.HVAC_FAULT, null, "x", now.plusSeconds(1), now));
		assertThat(c.snapshot().state()).isEqualTo(CaseState.INVESTIGATING); // nothing changed

		c.resolve(AOIFE, RootCause.OTHER, " Tenant fit-out ", " Asked landlord ", now, now);
		assertThat(c.snapshot().rootCauseNote()).isEqualTo("Tenant fit-out");
		assertThat(c.snapshot().actionTaken()).isEqualTo("Asked landlord");
	}

	@Test
	void reopeningCountsAndRestartsTheResolveSla() {
		AnomalyCase c = monitoring();

		CaseChange change = c.recordRecovery(RecoveryOutcome.PARTIALLY_RECOVERED, LocalDate.of(2026, 10, 23), CALENDAR);

		assertThat(change.kind()).isEqualTo("REOPEN");
		assertThat(c.snapshot().state()).isEqualTo(CaseState.INVESTIGATING);
		assertThat(c.snapshot().reopenCount()).isOne();
		assertThat(c.snapshot().resolveBy()).isEqualTo(LocalDate.of(2026, 11, 2)); // High: 27-30 Oct and 2 Nov, skipping Mon 26 Oct
	}

	@Test
	void insufficientDataExtendsTwiceThenOnlyTheEnergyManagerCanCloseAsUnverified() {
		AnomalyCase c = monitoring();
		assertThat(c.recordRecovery(RecoveryOutcome.INSUFFICIENT_DATA, LocalDate.of(2026, 10, 23), CALENDAR).kind())
			.isEqualTo("EXTEND");
		conflict(() -> c.closeUnverified(MANAGER, "No data")); // only one extension so far
		c.recordRecovery(RecoveryOutcome.INSUFFICIENT_DATA, LocalDate.of(2026, 10, 30), CALENDAR);
		assertThat(c.recordRecovery(RecoveryOutcome.INSUFFICIENT_DATA, LocalDate.of(2026, 11, 6), CALENDAR).kind())
			.isEqualTo("EXTENSIONS_EXHAUSTED");
		assertThat(c.snapshot().extensions()).isEqualTo(2);
		assertThat(c.snapshot().state()).isEqualTo(CaseState.MONITORING);

		forbidden(() -> c.closeUnverified(AOIFE, "No data"));
		invalid(() -> c.closeUnverified(MANAGER, ""));
		c.closeUnverified(MANAGER, "Meter replaced; no comparable data");
		assertThat(c.snapshot().state()).isEqualTo(CaseState.CLOSED);
		assertThat(c.snapshot().unverified()).isTrue();
	}

	@Test
	void dismissalNeedsAReasonAndANoteAndIsFinal() {
		AnomalyCase c = opened();
		invalid(() -> c.dismiss(MANAGER, null, "note"));
		invalid(() -> c.dismiss(MANAGER, DismissReason.FALSE_POSITIVE, null));

		c.dismiss(MANAGER, DismissReason.EXPECTED_ACTIVITY, "Saturday open day");

		assertThat(c.snapshot().state()).isEqualTo(CaseState.DISMISSED);
		assertThat(c.snapshot().dismissReason()).isEqualTo(DismissReason.EXPECTED_ACTIVITY);
		conflict(() -> c.addOccurrence(Severity.LOW, Map.of()));
		conflict(() -> c.assign("aoife", MANAGER));
	}

	@Test
	void monitoringCantBeDismissed() {
		conflict(() -> monitoring().dismiss(MANAGER, DismissReason.FALSE_POSITIVE, "x"));
	}

	@Test
	void occurrencesOnlyRaiseSeverityAndKeepTheSla() {
		AnomalyCase c = AnomalyCase.open(UUID.randomUUID(), "r", UUID.randomUUID(), null,
				CaseType.NON_WORKING_DAY_HIGH_USAGE, Severity.MEDIUM, MON_5_OCT_0630, CALENDAR, Map.of()).anomalyCase();
		LocalDate resolveBy = c.snapshot().resolveBy();

		c.addOccurrence(Severity.LOW, Map.of());
		assertThat(c.snapshot().severity()).isEqualTo(Severity.MEDIUM);
		CaseChange raised = c.addOccurrence(Severity.HIGH, Map.of("candidate", "c2"));

		assertThat(c.snapshot().severity()).isEqualTo(Severity.HIGH);
		assertThat(c.snapshot().resolveBy()).isEqualTo(resolveBy);
		assertThat(raised.kind()).isEqualTo("OCCURRENCE_ADDED");
		assertThat(raised.details()).containsEntry("severity", "HIGH").containsEntry("candidate", "c2");
	}

	@Test
	void onlyTheEnergyManagerReassigns() {
		AnomalyCase c = investigating();
		forbidden(() -> c.assign("sean", AOIFE));
		CaseChange change = c.assign("sean", MANAGER);
		assertThat(change.kind()).isEqualTo("REASSIGNED");
		assertThat(change.details()).containsEntry("previous", "aoife").containsEntry("assignee", "sean");
		assertThat(c.snapshot().state()).isEqualTo(CaseState.INVESTIGATING);
	}

	@Test
	void aReverificationReopensAVerifiedCaseOnlyIfItNoLongerRecovered() {
		AnomalyCase c = monitoring();
		c.recordRecovery(RecoveryOutcome.RECOVERED, LocalDate.of(2026, 10, 23), CALENDAR);

		assertThat(c.recordReverification(RecoveryOutcome.RECOVERED, LocalDate.of(2026, 10, 27), CALENDAR)).isEmpty();
		assertThat(c.recordReverification(RecoveryOutcome.INSUFFICIENT_DATA, LocalDate.of(2026, 10, 27), CALENDAR))
			.isEmpty();
		assertThat(c.snapshot().state()).isEqualTo(CaseState.VERIFIED);

		CaseChange reopened = c.recordReverification(RecoveryOutcome.NOT_RECOVERED, LocalDate.of(2026, 10, 27), CALENDAR)
			.orElseThrow();

		assertThat(reopened.from()).isEqualTo(CaseState.VERIFIED);
		assertThat(reopened.to()).isEqualTo(CaseState.INVESTIGATING);
		assertThat(reopened.details()).containsEntry("reverification", true);
		assertThat(c.snapshot().reopenCount()).isOne();
		assertThat(c.snapshot().resolveBy()).isEqualTo(LocalDate.of(2026, 11, 3)); // High: 5 working days from 27 Oct
	}

	@Test
	void aClosedCaseIsNotReopenedByAReverification() {
		AnomalyCase c = monitoring();
		c.recordRecovery(RecoveryOutcome.RECOVERED, LocalDate.of(2026, 10, 23), CALENDAR);
		c.close(MANAGER);

		conflict(() -> c.recordReverification(RecoveryOutcome.NOT_RECOVERED, LocalDate.of(2026, 10, 27), CALENDAR));
	}

	@Test
	void restoringASnapshotGivesTheSameCase() {
		AnomalyCase.Snapshot s = monitoring().snapshot();
		assertThat(AnomalyCase.restore(s).snapshot()).isEqualTo(s);
	}

	// --- Fixtures ------------------------------------------------------------------------------------

	@Test
	void aCreepCaseWhoseVerificationIsDeferredCanBeClosedAsUnverifiedAtOnce() {
		AnomalyCase c = AnomalyCase.open(UUID.randomUUID(), "EN-2026-0003", UUID.randomUUID(), null,
				CaseType.AFTER_HOURS_BASELOAD_CREEP, Severity.MEDIUM, MON_5_OCT_0630, CALENDAR, Map.of()).anomalyCase();
		c.assign("aoife", SYSTEM);
		c.acknowledge(AOIFE, MON_5_OCT_0630);
		conflict(() -> c.recordVerificationDeferred("not yet")); // only once resolved
		c.resolve(AOIFE, RootCause.HVAC_SCHEDULE, null, "Night setback restored", MON_5_OCT_0630, MON_5_OCT_0630);

		CaseChange deferred = c.recordVerificationDeferred("Not verified from readings yet");
		assertThat(deferred).isEqualTo(new CaseChange("VERIFICATION_DEFERRED", CaseState.MONITORING,
				CaseState.MONITORING, null, Map.of("reason", "Not verified from readings yet")));

		forbidden(() -> c.closeUnverified(AOIFE, "Checked on site"));
		c.closeUnverified(MANAGER, "Night load back to 2.5 kW, checked on site"); // no extensions needed
		assertThat(c.snapshot().state()).isEqualTo(CaseState.CLOSED);
		assertThat(c.snapshot().unverified()).isTrue();
	}

	@Test
	void aVerifiableCaseHasNoDeferredVerification() {
		assertThat(CaseType.NON_WORKING_DAY_HIGH_USAGE.verifiable()).isTrue();
		assertThat(CaseType.DATA_QUALITY.verifiable()).isTrue();
		assertThat(CaseType.AFTER_HOURS_BASELOAD_CREEP.verifiable()).isFalse();
		conflict(() -> monitoring().recordVerificationDeferred("no"));
		conflict(() -> monitoring().closeUnverified(MANAGER, "No data")); // still needs its two extensions
	}

	private static AnomalyCase opened() {
		return AnomalyCase.open(UUID.randomUUID(), "EN-2026-0001", UUID.randomUUID(), null,
				CaseType.NON_WORKING_DAY_HIGH_USAGE, Severity.HIGH, MON_5_OCT_0630, CALENDAR, Map.of()).anomalyCase();
	}

	private static AnomalyCase investigating() {
		AnomalyCase c = opened();
		c.assign("aoife", SYSTEM);
		c.acknowledge(AOIFE, MON_5_OCT_0630);
		return c;
	}

	private static AnomalyCase monitoring() {
		AnomalyCase c = investigating();
		c.resolve(AOIFE, RootCause.HVAC_SCHEDULE, null, "Fixed", MON_5_OCT_0630, MON_5_OCT_0630);
		return c;
	}

	private static void invalid(ThrowingCallable call) {
		kind(call, Kind.INVALID_INPUT);
	}

	private static void conflict(ThrowingCallable call) {
		kind(call, Kind.ILLEGAL_TRANSITION);
	}

	private static void forbidden(ThrowingCallable call) {
		kind(call, Kind.FORBIDDEN);
	}

	private static void kind(ThrowingCallable call, Kind kind) {
		assertThatThrownBy(call).isInstanceOfSatisfying(CaseRuleViolation.class, e -> assertThat(e.kind()).isEqualTo(kind));
	}
}
