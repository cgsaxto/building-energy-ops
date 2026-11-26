package io.github.cgsaxto.energyops.cases.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import static io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation.Kind.FORBIDDEN;
import static io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation.Kind.ILLEGAL_TRANSITION;
import static io.github.cgsaxto.energyops.cases.domain.CaseRuleViolation.Kind.INVALID_INPUT;

/**
 * The case aggregate (docs/case-lifecycle.md). Every operation checks the transition table and its guards, then
 * returns the history entry it produced. No framework: persistence maps it to and from a {@link Snapshot}.
 */
public final class AnomalyCase {

	/** INSUFFICIENT_DATA extends the reporting period at most this often. */
	public static final int MAX_EXTENSIONS = 2;

	/**
	 * Every field of a case.
	 *
	 * @param meterId     set iff the type is per meter (DATA_QUALITY)
	 * @param assignee    staff subject; null while OPEN
	 * @param closingNote the dismissal note, or the note of a case closed as unverified
	 * @param unverified  closed as UNVERIFIED after the maximum extensions
	 */
	public record Snapshot(UUID id, String reference, UUID buildingId, UUID meterId, CaseType type, CaseState state,
			Severity severity, String assignee, Instant openedAt, LocalDate acknowledgeBy, LocalDate resolveBy,
			Instant acknowledgedAt, RootCause rootCause, String rootCauseNote, String actionTaken, Instant resolvedAt,
			DismissReason dismissReason, String closingNote, int reopenCount, int extensions, boolean unverified,
			long version) {
	}

	public record Opened(AnomalyCase anomalyCase, CaseChange change) {
	}

	private final UUID id;

	private final String reference;

	private final UUID buildingId;

	private final UUID meterId;

	private final CaseType type;

	private final Instant openedAt;

	private final LocalDate acknowledgeBy;

	private final long version;

	private CaseState state;

	private Severity severity;

	private String assignee;

	private LocalDate resolveBy;

	private Instant acknowledgedAt;

	private RootCause rootCause;

	private String rootCauseNote;

	private String actionTaken;

	private Instant resolvedAt;

	private DismissReason dismissReason;

	private String closingNote;

	private int reopenCount;

	private int extensions;

	private boolean unverified;

	private AnomalyCase(Snapshot x) {
		id = x.id();
		reference = x.reference();
		buildingId = x.buildingId();
		meterId = x.meterId();
		type = x.type();
		state = x.state();
		severity = x.severity();
		assignee = x.assignee();
		openedAt = x.openedAt();
		acknowledgeBy = x.acknowledgeBy();
		resolveBy = x.resolveBy();
		acknowledgedAt = x.acknowledgedAt();
		rootCause = x.rootCause();
		rootCauseNote = x.rootCauseNote();
		actionTaken = x.actionTaken();
		resolvedAt = x.resolvedAt();
		dismissReason = x.dismissReason();
		closingNote = x.closingNote();
		reopenCount = x.reopenCount();
		extensions = x.extensions();
		unverified = x.unverified();
		version = x.version();
	}

	public static AnomalyCase restore(Snapshot snapshot) {
		return new AnomalyCase(snapshot);
	}

	public Snapshot snapshot() {
		return new Snapshot(id, reference, buildingId, meterId, type, state, severity, assignee, openedAt,
				acknowledgeBy, resolveBy, acknowledgedAt, rootCause, rootCauseNote, actionTaken, resolvedAt,
				dismissReason, closingNote, reopenCount, extensions, unverified, version);
	}

	/** A new OPEN case with its SLA dates, counted from the opening day in Europe/Dublin (CASE-05). */
	public static Opened open(UUID id, String reference, UUID buildingId, UUID meterId, CaseType type,
			Severity severity, Instant openedAt, OrganisationCalendar calendar, Map<String, Object> details) {
		if (type.perMeter() != (meterId != null)) {
			throw new IllegalArgumentException(type + (type.perMeter() ? " needs" : " has no") + " meter");
		}
		Sla sla = Sla.of(severity, DublinTime.localDate(openedAt), calendar);
		AnomalyCase c = new AnomalyCase(new Snapshot(id, reference, buildingId, meterId, type, CaseState.OPEN,
				severity, null, openedAt, sla.acknowledgeBy(), sla.resolveBy(), null, null, null, null, null, null,
				null, 0, 0, false, 0));
		Map<String, Object> d = new HashMap<>(details);
		d.put("severity", severity.name());
		return new Opened(c, new CaseChange("OPENED", null, CaseState.OPEN, null, d));
	}

	/**
	 * Assigns an OPEN case (ASSIGN), or reassigns one already assigned (REASSIGNED, energy manager only, state
	 * unchanged). Whether the assignee may take the building's cases is the caller's check.
	 */
	public CaseChange assign(String newAssignee, Actor actor) {
		if (blank(newAssignee)) {
			throw new CaseRuleViolation(INVALID_INPUT, "An assignee is required");
		}
		if (state == CaseState.OPEN) {
			CaseState to = CaseTransitions.check(state, CaseAction.ASSIGN, actor);
			assignee = newAssignee;
			return move("ASSIGN", to, actor, Map.of("assignee", newAssignee));
		}
		if (!state.isOpen()) {
			throw new CaseRuleViolation(ILLEGAL_TRANSITION, "Can't reassign a case that is " + state);
		}
		if (!actor.energyManager()) {
			throw new CaseRuleViolation(FORBIDDEN, "Only the energy manager reassigns cases");
		}
		Map<String, Object> details = assignee == null ? Map.of("assignee", newAssignee)
				: Map.of("assignee", newAssignee, "previous", assignee);
		assignee = newAssignee;
		return move("REASSIGNED", state, actor, details);
	}

	public CaseChange acknowledge(Actor actor, Instant at) {
		CaseState to = CaseTransitions.check(state, CaseAction.ACKNOWLEDGE, actor);
		acknowledgedAt = at;
		return move("ACKNOWLEDGE", to, actor, Map.of());
	}

	/** CASE-06: a root cause, the action taken, and a resolution time not in the future. */
	public CaseChange resolve(Actor actor, RootCause cause, String causeNote, String action, Instant at, Instant now) {
		CaseState to = CaseTransitions.check(state, CaseAction.RESOLVE, actor);
		if (cause == null) {
			throw new CaseRuleViolation(INVALID_INPUT, "A root cause is required");
		}
		if (cause == RootCause.OTHER && blank(causeNote)) {
			throw new CaseRuleViolation(INVALID_INPUT, "Root cause OTHER needs an explanation");
		}
		if (blank(action)) {
			throw new CaseRuleViolation(INVALID_INPUT, "The action taken is required");
		}
		if (at == null || at.isAfter(now)) {
			throw new CaseRuleViolation(INVALID_INPUT, "The resolution time can't be in the future");
		}
		rootCause = cause;
		rootCauseNote = blank(causeNote) ? null : causeNote.strip();
		actionTaken = action.strip();
		resolvedAt = at;
		return move("RESOLVE", to, actor, Map.of("rootCause", cause.name(), "resolvedAt", at.toString()));
	}

	/**
	 * The system records a verification's recovery outcome (VER-04). RECOVERED verifies; NOT_RECOVERED,
	 * PARTIALLY_RECOVERED and WORSENED reopen (the resolve SLA restarts on {@code today}); INSUFFICIENT_DATA extends
	 * the reporting period, at most {@link #MAX_EXTENSIONS} times, after which the case waits in MONITORING for the
	 * energy manager to close it as unverified.
	 */
	public CaseChange recordRecovery(RecoveryOutcome outcome, LocalDate today, OrganisationCalendar calendar) {
		Map<String, Object> details = Map.of("outcome", outcome.name());
		return switch (outcome) {
			case RECOVERED -> move("VERIFY", CaseTransitions.check(state, CaseAction.VERIFY, Actor.SYSTEM),
					Actor.SYSTEM, details);
			case NOT_RECOVERED, PARTIALLY_RECOVERED, WORSENED -> {
				CaseState to = CaseTransitions.check(state, CaseAction.REOPEN, Actor.SYSTEM);
				reopenCount++;
				resolveBy = Sla.resolveBy(severity, today, calendar);
				yield move("REOPEN", to, Actor.SYSTEM, details);
			}
			case INSUFFICIENT_DATA -> {
				CaseState to = CaseTransitions.check(state, CaseAction.EXTEND, Actor.SYSTEM);
				if (extensions >= MAX_EXTENSIONS) {
					yield move("EXTENSIONS_EXHAUSTED", to, Actor.SYSTEM, details);
				}
				extensions++;
				yield move("EXTEND", to, Actor.SYSTEM, details);
			}
		};
	}

	/**
	 * VER-06: revised readings re-ran the verification of a VERIFIED case. If it no longer recovered, the case is
	 * reopened (its resolve SLA restarts on {@code today}); RECOVERED again, or too little data to say, leaves it
	 * VERIFIED.
	 *
	 * @return the change, if any
	 */
	public Optional<CaseChange> recordReverification(RecoveryOutcome outcome, LocalDate today,
			OrganisationCalendar calendar) {
		if (outcome == RecoveryOutcome.RECOVERED || outcome == RecoveryOutcome.INSUFFICIENT_DATA) {
			return Optional.empty();
		}
		CaseState to = CaseTransitions.check(state, CaseAction.REOPEN, Actor.SYSTEM);
		reopenCount++;
		resolveBy = Sla.resolveBy(severity, today, calendar);
		return Optional.of(move("REOPEN", to, Actor.SYSTEM,
				Map.of("outcome", outcome.name(), "reverification", true)));
	}

	/**
	 * The system records that this resolved case won't be verified from readings (its type's verification is
	 * deferred). The state stays MONITORING; the energy manager closes the case as unverified.
	 */
	public CaseChange recordVerificationDeferred(String reason) {
		if (state != CaseState.MONITORING || type.verifiable()) {
			throw new CaseRuleViolation(ILLEGAL_TRANSITION, "No deferred verification for a " + type + " case that is "
					+ state);
		}
		return move("VERIFICATION_DEFERRED", state, Actor.SYSTEM, Map.of("reason", reason));
	}

	public CaseChange close(Actor actor) {
		return move("CLOSE", CaseTransitions.check(state, CaseAction.CLOSE, actor), actor, Map.of());
	}

	/**
	 * Only after {@link #MAX_EXTENSIONS} extensions, or at once for a type whose verification is deferred
	 * ({@link CaseType#verifiable()}), with a note; the case's outcome is UNVERIFIED.
	 */
	public CaseChange closeUnverified(Actor actor, String note) {
		CaseState to = CaseTransitions.check(state, CaseAction.CLOSE_UNVERIFIED, actor);
		if (type.verifiable() && extensions < MAX_EXTENSIONS) {
			throw new CaseRuleViolation(ILLEGAL_TRANSITION,
					"A case can be closed as unverified only after " + MAX_EXTENSIONS + " extensions");
		}
		if (blank(note)) {
			throw new CaseRuleViolation(INVALID_INPUT, "A note is required");
		}
		closingNote = note.strip();
		unverified = true;
		return move("CLOSE_UNVERIFIED", to, actor, Map.of());
	}

	/** CASE-07: a reason and a note. */
	public CaseChange dismiss(Actor actor, DismissReason reason, String note) {
		CaseState to = CaseTransitions.check(state, CaseAction.DISMISS, actor);
		if (reason == null) {
			throw new CaseRuleViolation(INVALID_INPUT, "A dismissal reason is required");
		}
		if (blank(note)) {
			throw new CaseRuleViolation(INVALID_INPUT, "A note is required");
		}
		dismissReason = reason;
		closingNote = note.strip();
		return move("DISMISS", to, actor, Map.of("reason", reason.name()));
	}

	/**
	 * A new detection for this open case's subject and type (CASE-01). Severity only rises; the SLA dates stay those
	 * of the opening.
	 */
	public CaseChange addOccurrence(Severity detected, Map<String, Object> details) {
		if (!state.isOpen()) {
			throw new CaseRuleViolation(ILLEGAL_TRANSITION, "Can't add an occurrence to a case that is " + state);
		}
		severity = severity.max(detected);
		Map<String, Object> d = new HashMap<>(details);
		d.put("severity", severity.name());
		return move("OCCURRENCE_ADDED", state, Actor.SYSTEM, d);
	}

	private CaseChange move(String kind, CaseState to, Actor actor, Map<String, Object> details) {
		CaseState from = state;
		state = to;
		return new CaseChange(kind, from, to, actor.subject(), details);
	}

	private static boolean blank(String text) {
		return text == null || text.isBlank();
	}
}
