package io.github.cgsaxto.energyops.ingestion.domain;

import java.time.Instant;
import java.util.Comparator;

/**
 * Which of several stored readings for the same meter and interval is effective (ADR-0006):
 * highest quality rank, then newest {@code source_as_of}, then highest {@code batch_seq}.
 * The database view {@code meter_reading_current} implements the same order.
 */
public final class ReadingPrecedence {

	public static final Comparator<Ranked> ORDER = Comparator.comparingInt((Ranked r) -> r.quality().rank())
		.thenComparing(Ranked::sourceAsOf)
		.thenComparingLong(Ranked::batchSeq);

	private ReadingPrecedence() {
	}

	/** Anything that can be ranked: a stored revision or a candidate about to be stored. */
	public interface Ranked {

		ReadingQuality quality();

		Instant sourceAsOf();

		long batchSeq();
	}
}
