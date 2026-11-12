package io.github.cgsaxto.energyops.analysis.internal;

import java.io.Serial;

/**
 * A completion or result that must not be applied (schema violation, hash mismatch, wrong job, stale extract).
 * The SQS message is not acknowledged, so after its maximum receives it lands in the DLQ, where it raises an
 * alert instead of disappearing silently.
 */
class InvalidAnalysisResultException extends RuntimeException {

	@Serial
	private static final long serialVersionUID = 1L;

	InvalidAnalysisResultException(String message) {
		super(message);
	}
}
