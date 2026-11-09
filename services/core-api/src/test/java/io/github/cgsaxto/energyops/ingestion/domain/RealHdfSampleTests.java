package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Optional check against real, de-identified HDF exports kept <strong>outside</strong> the repository
 * (see docs/hdf-sample-check.md). Runs only when {@code HDF_SAMPLE_DIR} points at a folder of CSV files;
 * CI never has real data.
 *
 * <p>Pseudonymised MPRNs (e.g. {@code VALIDATION_A}) are replaced by a synthetic 11-digit MPRN in memory.
 */
@EnabledIfEnvironmentVariable(named = "HDF_SAMPLE_DIR", matches = ".+")
class RealHdfSampleTests {

	private static final Pattern FIRST_FIELD = Pattern.compile("(?m)^(?!MPRN,)[^,\\r\\n]+,");

	@Test
	void realExportsParseWithOnlyBoundedClockChangeRejections() throws IOException {
		List<Path> files;
		try (Stream<Path> listing = Files.list(Path.of(System.getenv("HDF_SAMPLE_DIR")))) {
			files = listing.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
		}
		assertThat(files).isNotEmpty();

		for (Path file : files) {
			String content = FIRST_FIELD.matcher(Files.readString(file)).replaceAll(SyntheticHdf.MPRN + ",");
			ParseResult result = new MeterFileParser().parse(new StringReader(content));
			List<DayCompleteness> days = DayCompleteness.of(result.readings());
			List<DayCompleteness> incomplete = days.stream().filter(d -> !d.complete())
				.filter(d -> !d.equals(days.getFirst()) && !d.equals(days.getLast())) // partial first/last day
				.toList();

			System.out.printf("%s: rows=%d accepted=%d ignoredExport=%d rejections=%s exemptAmbiguous=%d share=%s%n"
					+ "  incomplete full days: %s%n", file.getFileName(), result.dataRows(), result.readings().size(),
					result.ignoredExport(), result.rejectionsByReason(), result.exemptAmbiguous(),
					result.countedRejectedShare(), incomplete.stream()
						.map(d -> d.day() + " " + d.present() + "/" + d.expected()).collect(Collectors.joining(", ")));

			// Only clock-change ambiguity is rejected, always on the last Sunday of October, all exempt.
			assertThat(result.rejectionsByReason().keySet()).containsOnly(RejectionReason.AMBIGUOUS_LOCAL_TIME);
			assertThat(result.exemptAmbiguous()).isEqualTo(result.rejections().size());
			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0");
			// Every autumn change day in range: 46 of 50 intervals present (4 ambiguous rows rejected).
			assertThat(incomplete).filteredOn(d -> isAutumnChange(d.day()))
				.allSatisfy(d -> assertThat(d.present()).isEqualTo(46).as("autumn day " + d.day()))
				.isNotEmpty();
			// Spring change days are complete with 46 intervals.
			assertThat(days).filteredOn(d -> isSpringChange(d.day()))
				.allSatisfy(d -> assertThat(d.expected()).isEqualTo(46))
				.allSatisfy(d -> assertThat(d.complete()).isTrue());
		}
	}

	private static boolean isAutumnChange(LocalDate day) {
		return day.equals(day.with(Month.OCTOBER).with(TemporalAdjusters.lastInMonth(DayOfWeek.SUNDAY)));
	}

	private static boolean isSpringChange(LocalDate day) {
		return day.equals(day.with(Month.MARCH).with(TemporalAdjusters.lastInMonth(DayOfWeek.SUNDAY)));
	}
}
