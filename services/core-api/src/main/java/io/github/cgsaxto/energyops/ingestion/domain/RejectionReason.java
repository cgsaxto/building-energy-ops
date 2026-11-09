package io.github.cgsaxto.energyops.ingestion.domain;

/** Why a row was not accepted. Reported per line in the import batch (ING-07). */
public enum RejectionReason {
	MALFORMED_ROW,
	INVALID_MPRN,
	INVALID_VALUE,
	NEGATIVE_VALUE,
	VALUE_ABOVE_SANITY_CAP,
	UNSUPPORTED_READ_TYPE,
	INVALID_QUALITY,
	INVALID_TIMESTAMP,
	MISALIGNED_INTERVAL,
	/** Autumn repeated hour without an offset (ADR-0019). Structural: excluded from the 5 % threshold, bounded. */
	AMBIGUOUS_LOCAL_TIME,
	/** Wall time inside the spring gap; real files don't contain these. */
	NONEXISTENT_LOCAL_TIME,
	/** Same meter and interval more than once with different values. */
	CONFLICTING_DUPLICATE,
	/** Valid MPRN that isn't registered in the platform; counts toward the threshold (ADR-0020). */
	UNKNOWN_MPRN
}
