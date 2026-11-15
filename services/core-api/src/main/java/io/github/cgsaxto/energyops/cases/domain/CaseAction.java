package io.github.cgsaxto.energyops.cases.domain;

/** Everything that can move a case between states (docs/case-lifecycle.md, transition rules). */
public enum CaseAction {
	ASSIGN, ACKNOWLEDGE, RESOLVE, VERIFY, REOPEN, EXTEND, CLOSE, CLOSE_UNVERIFIED, DISMISS
}
