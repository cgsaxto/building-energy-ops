package io.github.cgsaxto.energyops.cases.domain;

/**
 * A case operation that the lifecycle rules don't allow. The kind tells the API how to answer: an illegal
 * transition is a conflict with the case's state (409), a forbidden actor 403, missing or invalid input 400.
 */
public class CaseRuleViolation extends RuntimeException {

	public enum Kind {
		ILLEGAL_TRANSITION, FORBIDDEN, INVALID_INPUT
	}

	private static final long serialVersionUID = 1L;

	private final Kind kind;

	public CaseRuleViolation(Kind kind, String message) {
		super(message);
		this.kind = kind;
	}

	public Kind kind() {
		return kind;
	}
}
