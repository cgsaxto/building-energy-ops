package io.github.cgsaxto.energyops.cases.domain;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import static io.github.cgsaxto.energyops.cases.domain.CaseAction.ACKNOWLEDGE;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.ASSIGN;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.CLOSE;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.CLOSE_UNVERIFIED;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.DISMISS;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.EXTEND;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.REOPEN;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.RESOLVE;
import static io.github.cgsaxto.energyops.cases.domain.CaseAction.VERIFY;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.ASSIGNED;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.CLOSED;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.DISMISSED;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.INVESTIGATING;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.MONITORING;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.OPEN;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.VERIFIED;

/**
 * The transition table of docs/case-lifecycle.md: which action leads from which state to which, and who may take
 * it. Guards that need data (root cause, extensions, recovery outcome) live in {@link AnomalyCase}.
 */
public final class CaseTransitions {

	private static final Map<CaseState, Map<CaseAction, CaseState>> TABLE = new EnumMap<>(CaseState.class);

	private static final Map<CaseAction, Predicate<Actor>> WHO = new EnumMap<>(CaseAction.class);

	static {
		for (CaseState state : CaseState.values()) {
			TABLE.put(state, new EnumMap<>(CaseAction.class));
		}
		TABLE.get(OPEN).put(ASSIGN, ASSIGNED);
		TABLE.get(ASSIGNED).put(ACKNOWLEDGE, INVESTIGATING);
		TABLE.get(INVESTIGATING).put(RESOLVE, MONITORING);
		TABLE.get(MONITORING).put(VERIFY, VERIFIED);
		TABLE.get(MONITORING).put(REOPEN, INVESTIGATING);
		TABLE.get(MONITORING).put(EXTEND, MONITORING);
		TABLE.get(MONITORING).put(CLOSE_UNVERIFIED, CLOSED);
		TABLE.get(VERIFIED).put(CLOSE, CLOSED);
		TABLE.get(VERIFIED).put(REOPEN, INVESTIGATING); // a re-verification after revised data (VER-06)
		for (CaseState state : new CaseState[] { OPEN, ASSIGNED, INVESTIGATING }) {
			TABLE.get(state).put(DISMISS, DISMISSED);
		}

		WHO.put(ASSIGN, a -> a.system() || a.energyManager());
		WHO.put(ACKNOWLEDGE, Actor::assignee);
		WHO.put(RESOLVE, Actor::assignee);
		WHO.put(VERIFY, Actor::system);
		WHO.put(REOPEN, Actor::system);
		WHO.put(EXTEND, Actor::system);
		WHO.put(CLOSE, Actor::energyManager);
		WHO.put(CLOSE_UNVERIFIED, Actor::energyManager);
		WHO.put(DISMISS, a -> a.assignee() || a.energyManager());
	}

	private CaseTransitions() {
	}

	public static Optional<CaseState> target(CaseState from, CaseAction action) {
		return Optional.ofNullable(TABLE.get(from).get(action));
	}

	public static boolean permits(CaseAction action, Actor actor) {
		return WHO.get(action).test(actor);
	}

	/**
	 * @return the state after the action
	 * @throws CaseRuleViolation ILLEGAL_TRANSITION if the action isn't possible from this state, FORBIDDEN if
	 *                           the actor may not take it
	 */
	public static CaseState check(CaseState from, CaseAction action, Actor actor) {
		CaseState to = target(from, action).orElseThrow(() -> new CaseRuleViolation(
				CaseRuleViolation.Kind.ILLEGAL_TRANSITION, "Can't " + action + " a case that is " + from));
		if (!permits(action, actor)) {
			throw new CaseRuleViolation(CaseRuleViolation.Kind.FORBIDDEN, "Not allowed to " + action + " this case");
		}
		return to;
	}
}
