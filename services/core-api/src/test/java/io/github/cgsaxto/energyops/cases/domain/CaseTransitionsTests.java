package io.github.cgsaxto.energyops.cases.domain;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.cases.domain.CaseAction.*;
import static io.github.cgsaxto.energyops.cases.domain.CaseState.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Every state × action pair against the table in docs/case-lifecycle.md. */
class CaseTransitionsTests {

	/** Copied from the documentation, not from the code under test. */
	static final Map<String, CaseState> DOCUMENTED = Map.ofEntries(
			Map.entry("OPEN ASSIGN", ASSIGNED),
			Map.entry("ASSIGNED ACKNOWLEDGE", INVESTIGATING),
			Map.entry("INVESTIGATING RESOLVE", MONITORING),
			Map.entry("MONITORING VERIFY", VERIFIED),
			Map.entry("MONITORING REOPEN", INVESTIGATING),
			Map.entry("MONITORING EXTEND", MONITORING),
			Map.entry("VERIFIED CLOSE", CLOSED),
			Map.entry("VERIFIED REOPEN", INVESTIGATING),
			Map.entry("MONITORING CLOSE_UNVERIFIED", CLOSED),
			Map.entry("OPEN DISMISS", DISMISSED),
			Map.entry("ASSIGNED DISMISS", DISMISSED),
			Map.entry("INVESTIGATING DISMISS", DISMISSED));

	@Test
	void everyStateAndActionMatchesTheDocumentedTable() {
		for (CaseState from : CaseState.values()) {
			for (CaseAction action : CaseAction.values()) {
				assertThat(CaseTransitions.target(from, action)).as(from + " " + action)
					.isEqualTo(Optional.ofNullable(DOCUMENTED.get(from + " " + action)));
			}
		}
	}

	@Test
	void closedAndDismissedAreFinal() {
		for (CaseAction action : CaseAction.values()) {
			assertThat(CaseTransitions.target(CLOSED, action)).isEmpty();
			assertThat(CaseTransitions.target(DISMISSED, action)).isEmpty();
		}
		assertThat(CLOSED.isOpen()).isFalse();
		assertThat(DISMISSED.isOpen()).isFalse();
		assertThat(MONITORING.isOpen()).isTrue();
	}

	@Test
	void whoMayTakeEachAction() {
		Actor system = Actor.SYSTEM;
		Actor manager = Actor.user("em", true, false);
		Actor assignee = Actor.user("fm", false, true);
		Actor bystander = Actor.user("other", false, false);
		record Rule(CaseAction action, boolean system, boolean manager, boolean assignee) {
		}
		for (Rule r : new Rule[] { new Rule(ASSIGN, true, true, false), new Rule(ACKNOWLEDGE, false, false, true),
				new Rule(RESOLVE, false, false, true), new Rule(VERIFY, true, false, false),
				new Rule(REOPEN, true, false, false), new Rule(EXTEND, true, false, false),
				new Rule(CLOSE, false, true, false), new Rule(CLOSE_UNVERIFIED, false, true, false),
				new Rule(DISMISS, false, true, true) }) {
			assertThat(CaseTransitions.permits(r.action(), system)).as(r.action() + " system").isEqualTo(r.system());
			assertThat(CaseTransitions.permits(r.action(), manager)).as(r.action() + " manager").isEqualTo(r.manager());
			assertThat(CaseTransitions.permits(r.action(), assignee)).as(r.action() + " assignee")
				.isEqualTo(r.assignee());
			assertThat(CaseTransitions.permits(r.action(), bystander)).as(r.action() + " bystander").isFalse();
		}
	}

	@Test
	void illegalTransitionIsAConflictAndAForbiddenActorIsForbidden() {
		assertThatThrownBy(() -> CaseTransitions.check(OPEN, RESOLVE, Actor.user("fm", false, true)))
			.isInstanceOfSatisfying(CaseRuleViolation.class,
					e -> assertThat(e.kind()).isEqualTo(CaseRuleViolation.Kind.ILLEGAL_TRANSITION));
		assertThatThrownBy(() -> CaseTransitions.check(ASSIGNED, ACKNOWLEDGE, Actor.user("em", true, false)))
			.isInstanceOfSatisfying(CaseRuleViolation.class,
					e -> assertThat(e.kind()).isEqualTo(CaseRuleViolation.Kind.FORBIDDEN));
	}
}
