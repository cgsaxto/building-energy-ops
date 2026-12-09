package io.github.cgsaxto.energyops.ingestion.domain;

import io.github.cgsaxto.energyops.buildings.Mprn;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.ingestion.domain.ParseResult.DEFAULT_MAX_REJECTED_SHARE;
import static io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf.MPRN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The test list from ADR-0019, plus format and validation edge cases. */
class MeterFileParserTests {

	private static final LocalDate AUTUMN_2025 = LocalDate.of(2025, 10, 26);

	private static final LocalDate SPRING_2026 = LocalDate.of(2026, 3, 29);

	private final MeterFileParser parser = new MeterFileParser();

	private ParseResult parse(String content) throws IOException {
		return parser.parse(new StringReader(content));
	}

	@Nested
	class ClockChanges {

		@Test
		void autumnDayImportOnlyAcceptsUniqueRowsAndExemptsTheFourAmbiguousOnes() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(SyntheticHdf.importOnly(AUTUMN_2025)));

			assertThat(result.dataRows()).isEqualTo(50);
			assertThat(result.readings()).hasSize(46);
			assertThat(result.rejectionsByReason()).containsExactlyEntriesOf(
					java.util.Map.of(RejectionReason.AMBIGUOUS_LOCAL_TIME, 4L));
			assertThat(result.exemptAmbiguous()).isEqualTo(4);
			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0");
			assertThat(result.exceedsRejectionThreshold(DEFAULT_MAX_REJECTED_SHARE)).isFalse();
		}

		@Test
		void autumnDayWithThreeMalformedRowsFailsTheThreshold() throws IOException {
			List<String> lines = new ArrayList<>(SyntheticHdf.importOnly(AUTUMN_2025));
			for (int i = 10; i < 13; i++) { // corrupt three rows outside the repeated hour
				lines.set(i, lines.get(i).replaceFirst(",[0-9.]+,", ",abc,"));
			}

			ParseResult result = parse(SyntheticHdf.file(lines));

			assertThat(result.countedRejections()).isEqualTo(3);
			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0.06"); // 3 / 50
			assertThat(result.exceedsRejectionThreshold(DEFAULT_MAX_REJECTED_SHARE)).isTrue();
		}

		@Test
		void ambiguityExemptionIsBoundedPerMeterAndDay() throws IOException {
			List<String> lines = new ArrayList<>(SyntheticHdf.importOnly(AUTUMN_2025));
			// Two extra copies of an ambiguous wall time: 6 ambiguous rows, only 4 exempt.
			String ambiguous = lines.stream().filter(l -> l.endsWith("26-10-2025 01:30")).findFirst().orElseThrow();
			lines.add(ambiguous);
			lines.add(ambiguous);

			ParseResult result = parse(SyntheticHdf.file(lines));

			assertThat(result.rejectionsByReason().get(RejectionReason.AMBIGUOUS_LOCAL_TIME)).isEqualTo(6L);
			assertThat(result.exemptAmbiguous()).isEqualTo(4);
			assertThat(result.countedRejections()).isEqualTo(2);
		}

		@Test
		void springDayHas46IntervalsAllAccepted() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(SyntheticHdf.importOnly(SPRING_2026)));

			assertThat(result.readings()).hasSize(46);
			assertThat(result.rejections()).isEmpty();
			assertThat(DayCompleteness.of(result.readings()))
				.containsExactly(new DayCompleteness(new Mprn(MPRN), SPRING_2026, 46, 46));
		}

		@Test
		void wallTimeInsideTheSpringGapIsRejectedAsNonexistent() throws IOException {
			List<String> lines = new ArrayList<>(SyntheticHdf.importOnly(SPRING_2026));
			lines.add(MPRN + ",1.000,Active Import Interval (kW),29-03-2026 01:30");

			ParseResult result = parse(SyntheticHdf.file(lines));

			assertThat(result.rejectionsByReason()).containsEntry(RejectionReason.NONEXISTENT_LOCAL_TIME, 1L);
			assertThat(result.readings()).hasSize(46);
		}

		@Test
		void endIsResolvedToAnInstantBeforeSubtractingThirtyMinutes() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(List.of(
					MPRN + ",1.000,Active Import Interval (kW),30-03-2025 02:00",    // first IST label after the gap
					MPRN + ",1.000,Active Import Interval (kW),26-10-2025 02:00"))); // first GMT label after the repeat

			assertThat(result.readings()).extracting(ParsedReading::intervalStart).containsExactly(
					Instant.parse("2025-03-30T00:30:00Z"),
					Instant.parse("2025-10-26T01:30:00Z"));
		}

		@Test
		void autumnDayCompletenessReportsFourMissing() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(SyntheticHdf.importOnly(AUTUMN_2025)));

			assertThat(DayCompleteness.of(result.readings()))
				.containsExactly(new DayCompleteness(new Mprn(MPRN), AUTUMN_2025, 50, 46));
		}

		@Test
		void syntheticOct2026KwhExportStructureMatchesEsbNetworksDecember2026Confirmation() throws IOException {
			// Synthetic replica of the 24-26 Oct 2026 Active Import Interval (kWh) export structure
			// confirmed by ESB Networks Customer Care on 7 Dec 2026 (5-column header, reverse-chronological
			// rows, scientific-notation small kWh values, offset-less repeated 01:30 / 01:00 pairs on 25 Oct).
			List<String> lines = new ArrayList<>();
			lines.add("MPRN,Meter Serial Number,Read Value,Read Type,Read Date and End Time");
			java.time.LocalDateTime cursor = java.time.LocalDateTime.of(2026, 10, 26, 23, 30);
			java.time.LocalDateTime stop = java.time.LocalDateTime.of(2026, 10, 24, 0, 0);
			java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("dd-MM-uuuu HH:mm");
			while (!cursor.isBefore(stop)) {
				lines.add(MPRN + ",XXXXXXXX,1E-3,Active Import Interval (kWh)," + cursor.format(fmt));
				if (cursor.equals(java.time.LocalDateTime.of(2026, 10, 25, 1, 0))) {
					// Repeated 01:30 and 01:00 wall times on the autumn clock-change night (50 rows on 25 Oct).
					lines.add(MPRN + ",XXXXXXXX,1E-3,Active Import Interval (kWh),25-10-2026 01:30");
					lines.add(MPRN + ",XXXXXXXX,1E-3,Active Import Interval (kWh),25-10-2026 01:00");
				}
				cursor = cursor.minusMinutes(30);
			}

			ParseResult result = parse(String.join("\n", lines));

			assertThat(result.format()).isEqualTo(MeterFileFormat.HDF);
			assertThat(result.dataRows()).isEqualTo(146);
			assertThat(result.readings()).hasSize(142);
			assertThat(result.readings()).allSatisfy(r -> assertThat(r.kwh()).isEqualByComparingTo("0.001"));
			assertThat(result.rejectionsByReason()).containsExactlyEntriesOf(
					java.util.Map.of(RejectionReason.AMBIGUOUS_LOCAL_TIME, 4L));
			assertThat(result.exemptAmbiguous()).isEqualTo(4);
			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0");
		}
	}

	@Nested
	class DayAttribution {

		@Test
		void intervalEndingAtMidnightBelongsToThePreviousDay() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(List.of(
					MPRN + ",1.000,Active Import Interval (kW),28-10-2025 00:00")));

			ParsedReading reading = result.readings().getFirst();
			assertThat(reading.intervalStart()).isEqualTo(Instant.parse("2025-10-27T23:30:00Z"));
			assertThat(reading.localDay()).isEqualTo(LocalDate.of(2025, 10, 27));
		}

		@Test
		void aFourIntervalGapIsReportedWithItsDate() throws IOException {
			LocalDate day = LocalDate.of(2026, 5, 24);
			List<String> lines = new ArrayList<>(SyntheticHdf.lines(MPRN, day.minusDays(1), day.plusDays(1), "kW", false));
			lines.removeIf(l -> l.contains("24-05-2026 10:") || l.contains("24-05-2026 11:")); // 4 intervals

			List<DayCompleteness> days = DayCompleteness.of(parse(SyntheticHdf.file(lines)).readings());

			assertThat(days).extracting(DayCompleteness::day, DayCompleteness::missing).containsExactly(
					org.assertj.core.groups.Tuple.tuple(day.minusDays(1), 0),
					org.assertj.core.groups.Tuple.tuple(day, 4),
					org.assertj.core.groups.Tuple.tuple(day.plusDays(1), 0));
		}
	}

	@Nested
	class UnitsAndChannels {

		@Test
		void kwReadsAreHalvedAndExportRowsAreIgnoredNotRejected() throws IOException {
			LocalDate day = LocalDate.of(2026, 6, 1);
			ParseResult result = parse(SyntheticHdf.file(SyntheticHdf.lines(MPRN, day, day, "kW", true)));

			assertThat(result.dataRows()).isEqualTo(96);
			assertThat(result.ignoredExport()).isEqualTo(48);
			assertThat(result.rejections()).isEmpty();
			ParsedReading first = result.readings().getFirst();
			assertThat(first.kwh()).isEqualByComparingTo(SyntheticHdf.importValue(first.intervalStart())
				.multiply(new BigDecimal("0.5")));
		}

		@Test
		void kwhReadsAreTakenAsIs() throws IOException {
			LocalDate day = LocalDate.of(2026, 6, 1);
			ParseResult result = parse(SyntheticHdf.file(SyntheticHdf.lines(MPRN, day, day, "kWh", true)));

			ParsedReading first = result.readings().getFirst();
			assertThat(first.kwh()).isEqualByComparingTo(SyntheticHdf.importValue(first.intervalStart()));
			assertThat(first.quality()).isEqualTo(ReadingQuality.ACTUAL);
		}

		@Test
		void thresholdIgnoresExportRowsInTheDenominator() throws IOException {
			LocalDate day = LocalDate.of(2026, 6, 1);
			List<String> lines = new ArrayList<>(SyntheticHdf.lines(MPRN, day, day, "kW", true));
			int corrupted = 0;
			for (int i = 0; i < lines.size() && corrupted < 3; i++) {
				if (lines.get(i).contains("Import")) {
					lines.set(i, lines.get(i).replaceFirst(",[0-9.]+,", ",-1,"));
					corrupted++;
				}
			}

			ParseResult result = parse(SyntheticHdf.file(lines));

			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0.0625"); // 3 / 48 import rows
		}
	}

	@Nested
	class HeadersAndRows {

		@Test
		void communityHeaderWithSerialAndBomAndExtraColumnIsAccepted() throws IOException {
			String content = "﻿" + SyntheticHdf.HEADER_WITH_SERIAL + ",Extra\n"
					+ MPRN + ",33831590,1.000,Active Import Interval (kW),07-06-2024 01:00,x\r\n";

			ParseResult result = parse(content);

			assertThat(result.format()).isEqualTo(MeterFileFormat.HDF);
			assertThat(result.readings()).singleElement()
				.satisfies(r -> assertThat(r.intervalStart()).isEqualTo(Instant.parse("2024-06-06T23:30:00Z")));
		}

		@Test
		void eachInvalidRowGetsItsOwnReasonAndLine() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(List.of(
					"VALIDATION_A,1.000,Active Import Interval (kW),07-06-2024 01:00",
					MPRN + ",1.000,Reactive Import Interval (kvarh),07-06-2024 01:00",
					MPRN + ",-0.5,Active Import Interval (kW),07-06-2024 01:00",
					MPRN + ",5000,Active Import Interval (kW),07-06-2024 01:30",
					MPRN + ",1.000,Active Import Interval (kW),2024-06-07 02:00",
					MPRN + ",1.000,Active Import Interval (kW),07-06-2024 02:15",
					MPRN + ",\"1.000,Active Import Interval (kW),07-06-2024 02:30")));

			assertThat(result.rejections()).extracting(Rejection::line, Rejection::reason).containsExactly(
					org.assertj.core.groups.Tuple.tuple(2, RejectionReason.INVALID_MPRN),
					org.assertj.core.groups.Tuple.tuple(3, RejectionReason.UNSUPPORTED_READ_TYPE),
					org.assertj.core.groups.Tuple.tuple(4, RejectionReason.NEGATIVE_VALUE),
					org.assertj.core.groups.Tuple.tuple(5, RejectionReason.VALUE_ABOVE_SANITY_CAP),
					org.assertj.core.groups.Tuple.tuple(6, RejectionReason.INVALID_TIMESTAMP),
					org.assertj.core.groups.Tuple.tuple(7, RejectionReason.MISALIGNED_INTERVAL),
					org.assertj.core.groups.Tuple.tuple(8, RejectionReason.MALFORMED_ROW));
		}

		@Test
		void identicalDuplicatesApplyOnceAndConflictingDuplicatesAreAllRejected() throws IOException {
			ParseResult result = parse(SyntheticHdf.file(List.of(
					MPRN + ",1.000,Active Import Interval (kW),07-06-2024 01:00",
					MPRN + ",1.000,Active Import Interval (kW),07-06-2024 01:00",
					MPRN + ",1.000,Active Import Interval (kW),07-06-2024 01:30",
					MPRN + ",2.000,Active Import Interval (kW),07-06-2024 01:30")));

			assertThat(result.readings()).hasSize(1);
			assertThat(result.duplicateIdentical()).isEqualTo(1);
			assertThat(result.rejections()).extracting(Rejection::reason)
				.containsExactly(RejectionReason.CONFLICTING_DUPLICATE, RejectionReason.CONFLICTING_DUPLICATE);
		}

		@Test
		void unknownHeaderAndEmptyFileAreRejectedAsAWhole() {
			assertThatThrownBy(() -> parse("date,value\n2026-01-01,1\n")).isInstanceOf(UnsupportedMeterFileException.class);
			assertThatThrownBy(() -> parse("")).isInstanceOf(UnsupportedMeterFileException.class);
		}
	}

	@Nested
	class GenericFormat {

		@Test
		void explicitOffsetsDisambiguateTheRepeatedHour() throws IOException {
			ParseResult result = parse("""
					mprn,interval_start,kwh,quality
					10000000001,2026-10-25T01:00+01:00,0.5,ACTUAL
					10000000001,2026-10-25T01:00Z,0.6,ESTIMATED
					""");

			assertThat(result.format()).isEqualTo(MeterFileFormat.GENERIC);
			assertThat(result.readings()).extracting(ParsedReading::intervalStart, ParsedReading::quality).containsExactly(
					org.assertj.core.groups.Tuple.tuple(Instant.parse("2026-10-25T00:00:00Z"), ReadingQuality.ACTUAL),
					org.assertj.core.groups.Tuple.tuple(Instant.parse("2026-10-25T01:00:00Z"), ReadingQuality.ESTIMATED));
		}

		@Test
		void localTimesWithoutOffsetAndBadQualityAreRejected() throws IOException {
			ParseResult result = parse("""
					mprn,interval_start,kwh,quality
					10000000001,2026-10-25T01:00,0.5,ACTUAL
					10000000001,2026-10-25T03:00Z,0.5,MEASURED
					10000000001,2026-10-25T03:10Z,0.5,ACTUAL
					""");

			assertThat(result.rejections()).extracting(Rejection::reason).containsExactly(
					RejectionReason.INVALID_TIMESTAMP, RejectionReason.INVALID_QUALITY, RejectionReason.MISALIGNED_INTERVAL);
		}
	}
}
