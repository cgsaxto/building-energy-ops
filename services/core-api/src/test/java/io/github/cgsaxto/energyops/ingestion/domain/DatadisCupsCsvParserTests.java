package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.ingestion.domain.CupsTests.validCups;
import static io.github.cgsaxto.energyops.ingestion.domain.ParseResult.DEFAULT_MAX_REJECTED_SHARE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatadisCupsCsvParserTests {

	private static final String HEADER = "CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion";

	private static final String CUPS_MADRID = validCups("0021000000000001", "0F");

	private static final String CUPS_ZARAGOZA = validCups("0031000000000042", "");

	private final DatadisCupsCsvParser parser = new DatadisCupsCsvParser();

	private EuParseResult parse(String content) throws IOException {
		return parser.parse(new StringReader(content));
	}

	@Test
	void parsesFullNormalMadridDayWithSpanishCommaAndDotDecimalsAnd24HourRollover() throws IOException {
		List<String> lines = new ArrayList<>();
		lines.add("\uFEFF" + HEADER + ";AE_kWh");
		for (int h = 1; h <= 24; h++) {
			String kwh = (h % 2 == 0) ? h + ",250" : h + ".500";
			String metodo = (h == 24) ? "Estimada" : "Real";
			lines.add("%s;2026/05/12;%02d:00;%s;%s;0,000".formatted(CUPS_MADRID, h, kwh, metodo));
		}

		EuParseResult result = parse(String.join("\n", lines));

		assertThat(result.formatCode()).isEqualTo(DatadisCupsCsvParser.FORMAT_CODE);
		assertThat(result.marketZone()).isEqualTo(DatadisCupsCsvParser.MADRID_ZONE);
		assertThat(result.dataRows()).isEqualTo(24);
		assertThat(result.rejections()).isEmpty();
		assertThat(result.readings()).hasSize(24);

		// First hour 01:00 CEST (UTC+2) -> start 2026-05-12T00:00+02:00 = 2026-05-11T22:00:00Z
		EuMeterReading first = result.readings().getFirst();
		assertThat(first.meterPointId()).isEqualTo(CUPS_MADRID);
		assertThat(first.countryCode()).isEqualTo("ES");
		assertThat(first.interval()).isEqualTo(Duration.ofHours(1));
		assertThat(first.intervalStart()).isEqualTo(Instant.parse("2026-05-11T22:00:00Z"));
		assertThat(first.localDay(DatadisCupsCsvParser.MADRID_ZONE)).isEqualTo(LocalDate.of(2026, 5, 12));
		assertThat(first.kwh()).isEqualByComparingTo("1.500");
		assertThat(first.quality()).isEqualTo(ReadingQuality.ACTUAL);

		// Final hour 24:00 CEST -> end 2026-05-13T00:00+02:00, start 2026-05-12T23:00+02:00 = 2026-05-12T21:00:00Z
		EuMeterReading last = result.readings().getLast();
		assertThat(last.intervalStart()).isEqualTo(Instant.parse("2026-05-12T21:00:00Z"));
		assertThat(last.localDay(DatadisCupsCsvParser.MADRID_ZONE)).isEqualTo(LocalDate.of(2026, 5, 12));
		assertThat(last.kwh()).isEqualByComparingTo("24.250");
		assertThat(last.quality()).isEqualTo(ReadingQuality.ESTIMATED);
	}

	@Nested
	class MadridClockChanges {

		@Test
		void springDayHas23ValidHoursAndRejectsNonexistent0200WallTime() throws IOException {
			// 2026-03-29: Europe/Madrid skips 02:00..02:59 (CET +01 -> CEST +02).
			List<String> lines = new ArrayList<>();
			lines.add(HEADER);
			for (int h = 1; h <= 24; h++) {
				lines.add("%s;2026/03/29;%02d:00;1,000;Real".formatted(CUPS_MADRID, h));
			}

			EuParseResult result = parse(String.join("\n", lines));

			assertThat(result.readings()).hasSize(23);
			assertThat(result.rejectionsByReason()).containsExactlyEntriesOf(
					Map.of(RejectionReason.NONEXISTENT_LOCAL_TIME, 1L));
			// Hora=03:00 CEST (+02:00) minus 1 elapsed hour -> 2026-03-29T00:00:00Z (01:00 CET)
			assertThat(result.readings().get(1).intervalStart()).isEqualTo(Instant.parse("2026-03-29T00:00:00Z"));
		}

		@Test
		void autumnDayRejectsOffsetlessRepeated0200AsBoundedExemptAmbiguity() throws IOException {
			// 2026-10-25: Europe/Madrid repeats 02:00..02:59 (CEST +02 -> CET +01) -> 25 intervals.
			List<String> lines = new ArrayList<>();
			lines.add(HEADER);
			for (int h = 1; h <= 24; h++) {
				lines.add("%s;2026/10/25;%02d:00;2,000;Real".formatted(CUPS_MADRID, h));
				if (h == 2) {
					lines.add("%s;2026/10/25;02:00;2,500;Real".formatted(CUPS_MADRID));
				}
			}

			EuParseResult result = parse(String.join("\n", lines));

			assertThat(result.dataRows()).isEqualTo(25);
			assertThat(result.readings()).hasSize(23);
			assertThat(result.rejectionsByReason()).containsExactlyEntriesOf(
					Map.of(RejectionReason.AMBIGUOUS_LOCAL_TIME, 2L));
			assertThat(result.exemptAmbiguous()).isEqualTo(2);
			assertThat(result.countedRejectedShare()).isEqualByComparingTo("0");
			assertThat(result.exceedsRejectionThreshold(DEFAULT_MAX_REJECTED_SHARE)).isFalse();
		}

		@Test
		void autumnExemptionIsBoundedToTwoRowsPerCupsAndDay() throws IOException {
			String csv = HEADER + "\n"
					+ CUPS_MADRID + ";2026/10/25;02:00;1,0;Real\n"
					+ CUPS_MADRID + ";2026/10/25;02:00;1,1;Real\n"
					+ CUPS_MADRID + ";2026/10/25;02:00;1,2;Real\n";

			EuParseResult result = parse(csv);

			assertThat(result.rejectionsByReason()).containsEntry(RejectionReason.AMBIGUOUS_LOCAL_TIME, 3L);
			assertThat(result.exemptAmbiguous()).isEqualTo(2);
			assertThat(result.countedRejections()).isEqualTo(1);
		}

		@Test
		void explicitUtcOffsetsDisambiguateRepeatedAutumnHourCleanly() throws IOException {
			String csv = HEADER + "\n"
					+ CUPS_MADRID + ";2026/10/25;02:00+02:00;1,25;Real\n"
					+ CUPS_MADRID + ";2026/10/25;02:00+01:00;1,75;Real\n";

			EuParseResult result = parse(csv);

			assertThat(result.rejections()).isEmpty();
			assertThat(result.readings()).extracting(EuMeterReading::intervalStart, EuMeterReading::kwh)
				.containsExactly(
						Tuple.tuple(Instant.parse("2026-10-24T23:00:00Z"), new BigDecimal("1.25")),
						Tuple.tuple(Instant.parse("2026-10-25T00:00:00Z"), new BigDecimal("1.75")));
		}
	}

	@Nested
	class ValidationAndOrderIndependence {

		@Test
		void classifiesEveryRowErrorWithLineNumber() throws IOException {
			String badCups = CUPS_MADRID.substring(0, 18) + "ZZ0F";
			String csv = String.join("\n",
					HEADER,
					badCups + ";2026/05/12;01:00;1,0;Real",
					CUPS_MADRID + ";2026/05/12;02:00;1,0;Medida",
					CUPS_MADRID + ";2026/05/12;03:00;1.234,56;Real",
					CUPS_MADRID + ";2026/05/12;04:00;-0,5;Real",
					CUPS_MADRID + ";2026/05/12;05:00;2500,0;Real",
					CUPS_MADRID + ";2026/02/30;06:00;1,0;Real",
					CUPS_MADRID + ";2026/05/12;25:00;1,0;Real",
					CUPS_MADRID + ";2026/05/12;07:30;1,0;Real",
					CUPS_MADRID + ";2026/05/12;\"08:00;1,0;Real");

			EuParseResult result = parse(csv);

			assertThat(result.readings()).isEmpty();
			assertThat(result.rejections()).extracting(Rejection::line, Rejection::reason).containsExactly(
					Tuple.tuple(2, RejectionReason.INVALID_MPRN),
					Tuple.tuple(3, RejectionReason.INVALID_QUALITY),
					Tuple.tuple(4, RejectionReason.INVALID_VALUE),
					Tuple.tuple(5, RejectionReason.NEGATIVE_VALUE),
					Tuple.tuple(6, RejectionReason.VALUE_ABOVE_SANITY_CAP),
					Tuple.tuple(7, RejectionReason.INVALID_TIMESTAMP),
					Tuple.tuple(8, RejectionReason.INVALID_TIMESTAMP),
					Tuple.tuple(9, RejectionReason.MISALIGNED_INTERVAL),
					Tuple.tuple(10, RejectionReason.MALFORMED_ROW));
		}

		@Test
		void deduplicatesIdenticalRowsAndRejectsConflictingDuplicates() throws IOException {
			String csv = String.join("\n",
					HEADER,
					CUPS_MADRID + ";2026/05/12;01:00;1,50;Real",
					CUPS_MADRID + ";2026/05/12;01:00;1.5;Real",
					CUPS_MADRID + ";2026/05/12;02:00;2,0;Real",
					CUPS_MADRID + ";2026/05/12;02:00;3,0;Real");

			EuParseResult result = parse(csv);

			assertThat(result.readings()).hasSize(1);
			assertThat(result.duplicateIdentical()).isEqualTo(1);
			assertThat(result.rejections()).extracting(Rejection::reason)
				.containsExactly(RejectionReason.CONFLICTING_DUPLICATE, RejectionReason.CONFLICTING_DUPLICATE);
		}

		@Test
		void outputIsIndependentOfRowOrderAcrossMultipleCups() throws IOException {
			List<String> rows = new ArrayList<>();
			for (int h = 1; h <= 6; h++) {
				rows.add("%s;2026/05/12;%02d:00;%d,2;Real".formatted(CUPS_MADRID, h, h));
				rows.add("%s;2026/05/12;%02d:00;%d,5;Real".formatted(CUPS_ZARAGOZA, h, h));
			}
			EuParseResult ordered = parse(HEADER + "\n" + String.join("\n", rows));

			List<String> shuffled = new ArrayList<>(rows);
			Collections.shuffle(shuffled, new Random(42));
			EuParseResult permuted = parse(HEADER + "\n" + String.join("\n", shuffled));

			assertThat(permuted.readings()).extracting(EuMeterReading::meterPointId, EuMeterReading::intervalStart,
					EuMeterReading::kwh)
				.containsExactlyElementsOf(ordered.readings()
					.stream()
					.map(r -> Tuple.tuple(r.meterPointId(), r.intervalStart(), r.kwh()))
					.toList());
		}

		@Test
		void rejectsEmptyOrUnknownHeader() {
			assertThatThrownBy(() -> parse("")).isInstanceOf(UnsupportedMeterFileException.class);
			assertThatThrownBy(() -> parse("MPRN,Read Value\n1,2\n")).isInstanceOf(UnsupportedMeterFileException.class);
		}
	}
}
