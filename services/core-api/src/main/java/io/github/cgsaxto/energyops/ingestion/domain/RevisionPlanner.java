package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Decides, for one meter, which incoming readings become new revisions and how each is classified
 * (ADR-0006, ADR-0020). Pure: no database, no clock. The caller holds the meter's advisory lock and
 * passes every stored revision of the affected intervals.
 */
public final class RevisionPlanner {

	private RevisionPlanner() {
	}

	/** A revision already stored in {@code meter_reading}. */
	public record StoredRevision(Instant intervalStart, int revision, BigDecimal kwh, ReadingQuality quality,
			Instant sourceAsOf, long batchSeq) implements ReadingPrecedence.Ranked {
	}

	/** One reading from the batch being applied. */
	public record IncomingReading(Instant intervalStart, BigDecimal kwh, ReadingQuality quality) {
	}

	/** Provenance shared by every reading of the batch. */
	public record BatchStamp(Instant sourceAsOf, long batchSeq) {
	}

	public record PlannedRevision(Instant intervalStart, int revision, BigDecimal kwh, ReadingQuality quality) {
	}

	public enum Outcome {
		/** First reading ever for this interval. */
		NEW,
		/** Same value and quality as the effective reading, and lower precedence: nothing stored (it can never win). */
		UNCHANGED,
		/**
		 * Same value and quality as the effective reading but <em>higher</em> precedence (e.g. a newer file
		 * confirming it): stored and now effective, but the effective value didn't change, so no revision event.
		 */
		CONFIRMED,
		/** Stored and now effective: the interval's effective value or quality changed. */
		REVISED,
		/** Stored for lineage, but a higher-precedence reading stays effective (e.g. an older estimate). */
		SUPERSEDED_ON_ARRIVAL
	}

	public record Plan(List<PlannedRevision> inserts, Map<Outcome, Integer> counts, List<Instant> revisedIntervals,
			List<Instant> newIntervals) {

		public int count(Outcome outcome) {
			return counts.getOrDefault(outcome, 0);
		}
	}

	/**
	 * @param existing every stored revision for the meter, for (at least) the incoming intervals
	 * @param incoming the batch's readings for the meter, at most one per interval (the parser deduplicates)
	 */
	public static Plan plan(Map<Instant, ? extends Collection<StoredRevision>> existing,
			Collection<IncomingReading> incoming, BatchStamp stamp) {
		Objects.requireNonNull(stamp);
		List<PlannedRevision> inserts = new ArrayList<>();
		Map<Outcome, Integer> counts = new java.util.EnumMap<>(Outcome.class);
		List<Instant> revised = new ArrayList<>();
		List<Instant> fresh = new ArrayList<>();

		for (IncomingReading reading : incoming) {
			Collection<StoredRevision> found = existing.get(reading.intervalStart());
			Collection<StoredRevision> stored = found == null ? List.of() : found;
			Outcome outcome;
			if (stored.isEmpty()) {
				outcome = Outcome.NEW;
				inserts.add(new PlannedRevision(reading.intervalStart(), 1, reading.kwh(), reading.quality()));
				fresh.add(reading.intervalStart());
			}
			else {
				StoredRevision effective = stored.stream().max(ReadingPrecedence.ORDER).orElseThrow();
				Candidate candidate = new Candidate(reading.quality(), stamp.sourceAsOf(), stamp.batchSeq());
				boolean outranks = ReadingPrecedence.ORDER.compare(candidate, effective) > 0;
				boolean same = sameReading(effective, reading);
				// Only a row that can never become effective may be skipped: same value AND lower precedence.
				// Skipping anything else would make the result depend on arrival order (ADR-0020).
				if (same && !outranks) {
					outcome = Outcome.UNCHANGED;
				}
				else {
					int nextRevision = stored.stream().mapToInt(StoredRevision::revision).max().orElse(0) + 1;
					inserts.add(new PlannedRevision(reading.intervalStart(), nextRevision, reading.kwh(), reading.quality()));
					if (same) {
						outcome = Outcome.CONFIRMED;
					}
					else if (outranks) {
						outcome = Outcome.REVISED;
						revised.add(reading.intervalStart());
					}
					else {
						outcome = Outcome.SUPERSEDED_ON_ARRIVAL;
					}
				}
			}
			counts.merge(outcome, 1, Integer::sum);
		}
		return new Plan(List.copyOf(inserts), Map.copyOf(counts), List.copyOf(revised), List.copyOf(fresh));
	}

	private static boolean sameReading(StoredRevision stored, IncomingReading incoming) {
		return stored.quality() == incoming.quality() && stored.kwh().compareTo(incoming.kwh()) == 0;
	}

	private record Candidate(ReadingQuality quality, Instant sourceAsOf, long batchSeq)
			implements ReadingPrecedence.Ranked {
	}
}
