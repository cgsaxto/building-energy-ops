package io.github.cgsaxto.energyops.ingestion.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Is a submitted file a duplicate of content that was already imported successfully (ADR-0020)?
 *
 * <ul>
 *   <li><b>Resend of the same source version</b>: same bytes, and no <em>explicit</em> newer
 *       {@code sourceAsOf}. This is a duplicate, and the caller gets the existing batch back.</li>
 *   <li><b>Republication with an explicitly newer source version</b>: same bytes, but the uploader states a
 *       {@code sourceAsOf} later than the latest successful import of that content. This is a new batch that
 *       goes through the revision flow (its rows become {@code CONFIRMED} or {@code REVISED}).</li>
 * </ul>
 *
 * Derived timestamps (receive time, S3 {@code LastModified}) are never "explicit": a provider re-dropping
 * the same file is a resend, not a new version.
 */
public final class ResendPolicy {

	private ResendPolicy() {
	}

	/** The most recent successful batch that imported the same bytes. */
	public record PreviousImport(Instant sourceAsOf) {
	}

	public static boolean isDuplicate(Optional<PreviousImport> latestSuccessful, boolean sourceAsOfExplicit,
			Instant sourceAsOf) {
		Objects.requireNonNull(sourceAsOf);
		if (latestSuccessful.isEmpty()) {
			return false;
		}
		boolean explicitlyNewer = sourceAsOfExplicit && sourceAsOf.isAfter(latestSuccessful.get().sourceAsOf());
		return !explicitlyNewer;
	}
}
