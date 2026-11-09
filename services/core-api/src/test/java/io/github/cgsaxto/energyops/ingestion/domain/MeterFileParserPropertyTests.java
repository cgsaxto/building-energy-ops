package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.StringReader;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import static org.assertj.core.api.Assertions.assertThat;

/** Row order must never change the outcome (ADR-0019: "row-order independence"). */
class MeterFileParserPropertyTests {

	private final MeterFileParser parser = new MeterFileParser();

	@Property(tries = 200)
	void shuffledRowsGiveIdenticalReadingsAndStatistics(@ForAll("days") LocalDate day, @ForAll long seed)
			throws IOException {
		List<String> lines = SyntheticHdf.lines(SyntheticHdf.MPRN, day, day.plusDays(1), "kW", true);
		List<String> shuffled = new ArrayList<>(lines);
		Collections.shuffle(shuffled, new Random(seed));

		ParseResult original = parser.parse(new StringReader(SyntheticHdf.file(lines)));
		ParseResult reordered = parser.parse(new StringReader(SyntheticHdf.file(shuffled)));

		assertThat(reordered.readings()).usingRecursiveFieldByFieldElementComparatorIgnoringFields("line")
			.containsExactlyElementsOf(original.readings());
		assertThat(reordered.rejectionsByReason()).isEqualTo(original.rejectionsByReason());
		assertThat(reordered.exemptAmbiguous()).isEqualTo(original.exemptAmbiguous());
		assertThat(DayCompleteness.of(reordered.readings())).isEqualTo(DayCompleteness.of(original.readings()));
	}

	@Property(tries = 200)
	void everyAcceptedReadingStartsOnAHalfHourAndCompletenessNeverExceedsTheCalendar(@ForAll("days") LocalDate day)
			throws IOException {
		ParseResult result = parser.parse(new StringReader(
				SyntheticHdf.file(SyntheticHdf.lines(SyntheticHdf.MPRN, day, day, "kWh", false))));

		assertThat(result.readings()).allSatisfy(r -> assertThat(r.intervalStart().getEpochSecond() % 1800).isZero());
		assertThat(DayCompleteness.of(result.readings())).allSatisfy(d -> assertThat(d.present()).isLessThanOrEqualTo(d.expected()));
	}

	/** Days from 2024 to 2027, biased towards the clock-change weekends. */
	@Provide
	Arbitrary<LocalDate> days() {
		Arbitrary<LocalDate> any = Arbitraries.integers().between(0, 365 * 4).map(i -> LocalDate.of(2024, 1, 1).plusDays(i));
		Arbitrary<LocalDate> clockChanges = Arbitraries.of(
				LocalDate.of(2024, 3, 31), LocalDate.of(2024, 10, 27), LocalDate.of(2025, 3, 30),
				LocalDate.of(2025, 10, 26), LocalDate.of(2026, 3, 29), LocalDate.of(2026, 10, 25));
		return Arbitraries.frequencyOf(net.jqwik.api.Tuple.of(3, any), net.jqwik.api.Tuple.of(1, clockChanges));
	}
}
