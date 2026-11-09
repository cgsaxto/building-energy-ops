package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.BatchStamp;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.IncomingReading;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.Outcome;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.Plan;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.StoredRevision;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality.ACTUAL;
import static io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality.ESTIMATED;
import static org.assertj.core.api.Assertions.assertThat;

/** The ADR-0006 table, the ADR-0020 refinement, and order independence. */
class RevisionPlannerTests {

	private static final Instant T = Instant.parse("2026-10-03T10:00:00Z");

	private static final Instant MON = Instant.parse("2026-10-05T05:00:00Z");

	private static final Instant TUE = Instant.parse("2026-10-06T05:00:00Z");

	private static final Instant WED = Instant.parse("2026-10-07T05:00:00Z");

	/** A tiny in-memory meter_reading table for one meter. */
	private static final class Table {

		final Map<Instant, List<StoredRevision>> rows = new HashMap<>();

		Plan apply(BatchStamp stamp, IncomingReading... readings) {
			Plan plan = RevisionPlanner.plan(rows, List.of(readings), stamp);
			plan.inserts().forEach(p -> rows.computeIfAbsent(p.intervalStart(), k -> new ArrayList<>())
				.add(new StoredRevision(p.intervalStart(), p.revision(), p.kwh(), p.quality(), stamp.sourceAsOf(),
						stamp.batchSeq())));
			return plan;
		}

		StoredRevision effective(Instant interval) {
			return rows.get(interval).stream().max(ReadingPrecedence.ORDER).orElseThrow();
		}
	}

	private static IncomingReading reading(String kwh, ReadingQuality quality) {
		return new IncomingReading(T, new BigDecimal(kwh), quality);
	}

	@Test
	void firstReadingIsNew() {
		Table table = new Table();

		Plan plan = table.apply(new BatchStamp(MON, 1), reading("1.0", ESTIMATED));

		assertThat(plan.count(Outcome.NEW)).isEqualTo(1);
		assertThat(plan.inserts()).singleElement().extracting(RevisionPlanner.PlannedRevision::revision).isEqualTo(1);
	}

	@Test
	void estimatedThenActualRevises() {
		Table table = new Table();
		table.apply(new BatchStamp(MON, 1), reading("1.0", ESTIMATED));

		Plan plan = table.apply(new BatchStamp(TUE, 2), reading("1.2", ACTUAL));

		assertThat(plan.count(Outcome.REVISED)).isEqualTo(1);
		assertThat(plan.revisedIntervals()).containsExactly(T);
		assertThat(table.effective(T).kwh()).isEqualByComparingTo("1.2");
	}

	@Test
	void olderEstimateArrivingAfterActualIsStoredButNotEffective() {
		Table table = new Table();
		table.apply(new BatchStamp(TUE, 1), reading("1.2", ACTUAL));

		Plan plan = table.apply(new BatchStamp(MON, 2), reading("1.0", ESTIMATED));

		assertThat(plan.count(Outcome.SUPERSEDED_ON_ARRIVAL)).isEqualTo(1);
		assertThat(plan.inserts()).singleElement().extracting(RevisionPlanner.PlannedRevision::revision).isEqualTo(2);
		assertThat(table.effective(T).kwh()).isEqualByComparingTo("1.2");
	}

	@Test
	void twoActualsTheNewerSourceWinsRegardlessOfArrival() {
		Table table = new Table();
		table.apply(new BatchStamp(TUE, 1), reading("1.3", ACTUAL));   // correction arrives first

		Plan plan = table.apply(new BatchStamp(MON, 2), reading("1.2", ACTUAL)); // original arrives later

		assertThat(plan.count(Outcome.SUPERSEDED_ON_ARRIVAL)).isEqualTo(1);
		assertThat(table.effective(T).kwh()).isEqualByComparingTo("1.3");
	}

	@Test
	void identicalButOlderIsUnchangedAndNotStored() {
		Table table = new Table();
		table.apply(new BatchStamp(TUE, 1), reading("1.000", ACTUAL));

		Plan plan = table.apply(new BatchStamp(MON, 2), reading("1.0", ACTUAL)); // same value, other scale, older

		assertThat(plan.count(Outcome.UNCHANGED)).isEqualTo(1);
		assertThat(plan.inserts()).isEmpty();
	}

	@Test
	void identicalButNewerIsStoredAsConfirmedWithoutARevisionEvent() {
		Table table = new Table();
		table.apply(new BatchStamp(MON, 1), reading("1.0", ACTUAL));

		Plan plan = table.apply(new BatchStamp(TUE, 2), reading("1.0", ACTUAL));

		assertThat(plan.count(Outcome.CONFIRMED)).isEqualTo(1);
		assertThat(plan.inserts()).hasSize(1);
		assertThat(plan.revisedIntervals()).isEmpty();
		assertThat(table.effective(T).sourceAsOf()).isEqualTo(TUE);
	}

	@Test
	void skippingANewerIdenticalRowWouldMakeTheResultOrderDependent() {
		// The counterexample the property test found: A(Mon)=1, B(Wed)=1, C(Tue)=2, all ACTUAL.
		// Correct answer in any order: B is newest, so 1. If B were skipped as "unchanged" after A,
		// C would wrongly win in the order A, B, C.
		Instant tue = TUE;
		Table abc = new Table();
		abc.apply(new BatchStamp(MON, 1), reading("1", ACTUAL));
		abc.apply(new BatchStamp(WED, 2), reading("1", ACTUAL));
		abc.apply(new BatchStamp(tue, 3), reading("2", ACTUAL));
		Table bac = new Table();
		bac.apply(new BatchStamp(WED, 1), reading("1", ACTUAL));
		bac.apply(new BatchStamp(MON, 2), reading("1", ACTUAL));
		bac.apply(new BatchStamp(tue, 3), reading("2", ACTUAL));

		assertThat(abc.effective(T).kwh()).isEqualByComparingTo("1");
		assertThat(bac.effective(T).kwh()).isEqualByComparingTo("1");
	}

	@Test
	void newerSourceReassertingAnOlderSupersededValueIsStoredAndBecomesEffective() {
		// ADR-0020: comparing with *any* stored revision would wrongly classify Wednesday's file as unchanged.
		Table table = new Table();
		table.apply(new BatchStamp(MON, 1), reading("1.0", ACTUAL));
		table.apply(new BatchStamp(TUE, 2), reading("1.5", ACTUAL));

		Plan plan = table.apply(new BatchStamp(WED, 3), reading("1.0", ACTUAL));

		assertThat(plan.count(Outcome.REVISED)).isEqualTo(1);
		assertThat(table.effective(T).kwh()).isEqualByComparingTo("1.0");
		assertThat(table.rows.get(T)).hasSize(3);
	}

	/**
	 * Applying the same batches in any order yields the same effective readings, as long as no two batches
	 * share (quality, source_as_of) for an interval with different values (ADR-0020). batch_seq is the
	 * arrival order, so it differs between permutations on purpose.
	 */
	@Property(tries = 300)
	void effectiveReadingsDoNotDependOnArrivalOrder(@ForAll long seed) {
		Random random = new Random(seed);
		List<Instant> intervals = List.of(T, T.plusSeconds(1800), T.plusSeconds(3600));
		record Batch(Instant sourceAsOf, List<IncomingReading> readings) {
		}
		List<Batch> batches = new ArrayList<>();
		for (int b = 0; b < 4; b++) {
			Instant sourceAsOf = MON.plusSeconds(3600L * b); // distinct per batch
			List<IncomingReading> readings = new ArrayList<>();
			for (Instant interval : intervals) {
				if (random.nextBoolean()) {
					readings.add(new IncomingReading(interval, BigDecimal.valueOf(random.nextInt(3)),
							random.nextBoolean() ? ACTUAL : ESTIMATED));
				}
			}
			batches.add(new Batch(sourceAsOf, readings));
		}
		List<Batch> shuffled = new ArrayList<>(batches);
		Collections.shuffle(shuffled, random);

		Table inOrder = new Table();
		Table reordered = new Table();
		for (int i = 0; i < batches.size(); i++) {
			inOrder.apply(new BatchStamp(batches.get(i).sourceAsOf(), i + 1),
					batches.get(i).readings().toArray(IncomingReading[]::new));
			reordered.apply(new BatchStamp(shuffled.get(i).sourceAsOf(), i + 1),
					shuffled.get(i).readings().toArray(IncomingReading[]::new));
		}

		assertThat(reordered.rows.keySet()).isEqualTo(inOrder.rows.keySet());
		for (Instant interval : inOrder.rows.keySet()) {
			StoredRevision a = inOrder.effective(interval);
			StoredRevision b = reordered.effective(interval);
			assertThat(b.kwh()).isEqualByComparingTo(a.kwh());
			assertThat(b.quality()).isEqualTo(a.quality());
			assertThat(b.sourceAsOf()).isEqualTo(a.sourceAsOf());
		}
	}
}
