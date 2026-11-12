package io.github.cgsaxto.energyops.analysis.internal;

import java.util.UUID;

/**
 * Crash points for the failure-scenario tests of ADR-0005 and ADR-0017. Production uses {@link #NONE}, which
 * does nothing; only integration tests register an implementation that throws.
 */
interface AnalysisFaults {

	AnalysisFaults NONE = new AnalysisFaults() {
	};

	/** Before the request is sent to SQS (simulates SQS being unavailable). */
	default void beforeRequestSend(UUID jobId) {
	}

	/** After a successful send, before the event publication is marked complete (simulates a crash). */
	default void afterRequestSend(UUID jobId) {
	}

	/** After a result was committed, before the SQS message is acknowledged (simulates a crash). */
	default void afterResultCommitted(UUID jobId) {
	}
}
