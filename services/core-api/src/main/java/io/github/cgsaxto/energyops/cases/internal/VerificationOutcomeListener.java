package io.github.cgsaxto.energyops.cases.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.CaseStateChanged;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;
import io.github.cgsaxto.energyops.cases.domain.CaseChange;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.RecoveryOutcome;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.verification.VerificationCompleted;
import io.github.cgsaxto.energyops.verification.VerificationDeferred;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * VER-04: a verification's recovery outcome moves a MONITORING case (RECOVERED → VERIFIED; NOT_RECOVERED,
 * PARTIALLY_RECOVERED, WORSENED → reopened; INSUFFICIENT_DATA → extended). The savings status never does; it is
 * recorded in the history. A re-run after revised readings (VER-06) can also reopen a VERIFIED case that no
 * longer recovered. Any other case (e.g. closed meanwhile) is left alone.
 */
@Component
class VerificationOutcomeListener {

	private static final Logger log = LoggerFactory.getLogger(VerificationOutcomeListener.class);

	private final CaseRepository cases;

	private final WorkingCalendar calendar;

	private final ApplicationEventPublisher events;

	private final Clock clock;

	VerificationOutcomeListener(CaseRepository cases, WorkingCalendar calendar, ApplicationEventPublisher events,
			Optional<Clock> clock) {
		this.cases = cases;
		this.calendar = calendar;
		this.events = events;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@ApplicationModuleListener
	void on(VerificationCompleted e) {
		Optional<AnomalyCase> found = cases.findForUpdate(e.caseId());
		CaseState state = found.map(c -> c.snapshot().state()).orElse(null);
		boolean reverification = e.rerun() && state == CaseState.VERIFIED;
		if (state != CaseState.MONITORING && !reverification) {
			log.info("Verification of {} ignored: the case is {}", e.caseReference(), state);
			return;
		}
		AnomalyCase c = found.get();
		CaseState before = c.snapshot().state();
		Instant now = clock.instant();
		RecoveryOutcome outcome = RecoveryOutcome.valueOf(e.recoveryOutcome());
		Optional<CaseChange> applied = reverification
				? c.recordReverification(outcome, DublinTime.localDate(now), calendar.current())
				: Optional.of(c.recordRecovery(outcome, DublinTime.localDate(now), calendar.current()));
		if (applied.isEmpty()) {
			return; // re-verified, still recovered (or too little data to say otherwise)
		}
		CaseChange change = applied.get();
		Map<String, Object> details = new HashMap<>(change.details());
		details.put("verification", e.verificationId().toString());
		details.put("savingsStatus", e.savingsStatus());
		if (e.savingsReason() != null) {
			details.put("savingsReason", e.savingsReason());
		}
		if (e.annualKwh() != null) {
			details.put("annualKwh", e.annualKwh().toPlainString());
		}
		cases.update(c);
		cases.appendEvent(e.caseId(), new CaseChange(change.kind(), change.from(), change.to(), null, details), now);
		events.publishEvent(new CaseStateChanged(e.caseId(), e.caseReference(), e.buildingId(), change.kind(),
				before.name(), c.snapshot().state().name(), null));
	}

	/** Phase 6e: the history says why no verification will move the case; it stays MONITORING. */
	@ApplicationModuleListener
	void on(VerificationDeferred e) {
		Optional<AnomalyCase> found = cases.findForUpdate(e.caseId());
		if (found.isEmpty() || found.get().snapshot().state() != CaseState.MONITORING) {
			log.info("Deferred verification of {} not recorded: the case is {}", e.caseReference(),
					found.map(c -> c.snapshot().state()).orElse(null));
			return;
		}
		CaseChange change = found.get().recordVerificationDeferred(e.reason());
		Map<String, Object> details = new HashMap<>(change.details());
		details.put("verification", e.verificationId().toString());
		cases.appendEvent(e.caseId(), new CaseChange(change.kind(), change.from(), change.to(), null, details),
				clock.instant());
	}
}
