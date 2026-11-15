package io.github.cgsaxto.energyops.cases.internal;

/** The case changed since the version the caller holds (If-Match): 412, the caller reloads and retries. */
class StaleCaseException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	StaleCaseException(String message) {
		super(message);
	}
}
