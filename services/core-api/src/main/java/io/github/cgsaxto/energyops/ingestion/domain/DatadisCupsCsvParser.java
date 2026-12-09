package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pluggable parser for official Spanish <strong>Datadis</strong> (CNMC / DSO unified portal) hourly
 * smart-meter CSV exports identified by {@link Cups} (ADR-0027).
 *
 * <p>Expected semicolon-delimited header (extra columns ignored):
 * {@code CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion}
 *
 * <p>Time and DST rules mirror ADR-0019 in {@code Europe/Madrid} (CET/CEST):
 * <ul>
 *   <li>{@code Fecha} is {@code yyyy/MM/dd} and {@code Hora} is the hourly interval <em>end</em>
 *       ({@code 01:00}–{@code 24:00}, with {@code 24:00} resolving to {@code 00:00} of {@code Fecha + 1 day}).</li>
 *   <li>The end timestamp is resolved to a unique {@link Instant} first and 1 elapsed hour is subtracted
 *       afterwards; explicit UTC offsets (e.g. {@code 02:00+02:00} / {@code 02:00+01:00}) disambiguate the
 *       repeated autumn CET/CEST hour cleanly.</li>
 *   <li>Offset-less repeated autumn wall times ({@code 02:00} on the last Sunday of October) are rejected as
 *       {@link RejectionReason#AMBIGUOUS_LOCAL_TIME} with a bounded per-CUPS-day threshold exemption of
 *       {@value #MAX_EXEMPT_AMBIGUOUS_PER_METER_DAY} rows; spring-gap wall times ({@code 02:00} on the last
 *       Sunday of March) are rejected as {@link RejectionReason#NONEXISTENT_LOCAL_TIME}.</li>
 *   <li>{@code Consumo_kWh} accepts both Spanish decimal comma ({@code 1,250}) and dot ({@code 1.250}), capped
 *       at {@value #DEFAULT_MAX_KWH_PER_HOUR} kWh/h (2 MW average, consistent with {@link MeterFileParser}).</li>
 *   <li>{@code Metodo_obtencion} maps {@code Real} to {@link ReadingQuality#ACTUAL} and {@code Estimada} to
 *       {@link ReadingQuality#ESTIMATED}.</li>
 * </ul>
 */
public final class DatadisCupsCsvParser implements EuMeterCsvParser {

	public static final String FORMAT_CODE = "SPAIN_DATADIS_CUPS";

	public static final ZoneId MADRID_ZONE = ZoneId.of("Europe/Madrid");

	public static final Duration INTERVAL = Duration.ofHours(1);

	/** Sanity cap per hourly interval (2 MWh/h = 2 MW average, matching MeterFileParser's 1000 kWh / 30 min). */
	public static final BigDecimal DEFAULT_MAX_KWH_PER_HOUR = new BigDecimal("2000");

	/** One repeated hourly wall time (02:00) x two occurrences per CUPS on the autumn clock-change day. */
	static final int MAX_EXEMPT_AMBIGUOUS_PER_METER_DAY = 2;

	private static final Set<String> REQUIRED_COLUMNS = Set.of("cups", "fecha", "hora", "consumo_kwh",
			"metodo_obtencion");

	private static final DateTimeFormatter FECHA_FORMAT = DateTimeFormatter.ofPattern("uuuu/MM/dd")
		.withResolverStyle(ResolverStyle.STRICT);

	private static final Pattern HORA_PATTERN = Pattern
		.compile("^(\\d{2}):(\\d{2})(Z|[+-]\\d{2}:\\d{2})?$");

	private static final Pattern DECIMAL_PATTERN = Pattern.compile("^-?\\d+([.,]\\d+)?$");

	private static final ZoneRules MADRID_RULES = MADRID_ZONE.getRules();

	private final BigDecimal maxKwhPerHour;

	public DatadisCupsCsvParser() {
		this(DEFAULT_MAX_KWH_PER_HOUR);
	}

	public DatadisCupsCsvParser(BigDecimal maxKwhPerHour) {
		this.maxKwhPerHour = Objects.requireNonNull(maxKwhPerHour);
	}

	@Override
	public String formatCode() {
		return FORMAT_CODE;
	}

	@Override
	public char delimiter() {
		return ';';
	}

	@Override
	public ZoneId marketZone() {
		return MADRID_ZONE;
	}

	@Override
	public boolean supportsHeader(List<String> headerColumns) {
		if (headerColumns == null) {
			return false;
		}
		Set<String> normalized = headerColumns.stream()
			.map(col -> col.toLowerCase(Locale.ROOT))
			.collect(java.util.stream.Collectors.toSet());
		return normalized.containsAll(REQUIRED_COLUMNS);
	}

	@Override
	public EuParseResult parse(Reader source) throws IOException {
		BufferedReader reader = new BufferedReader(source);
		String headerLine = reader.readLine();
		if (headerLine == null) {
			throw new UnsupportedMeterFileException("File is empty");
		}
		List<String> header = CsvLines.split(headerLine, delimiter());
		if (!supportsHeader(header)) {
			throw new UnsupportedMeterFileException(
					"Unrecognised Spain Datadis header; expected semicolon-delimited columns " + REQUIRED_COLUMNS);
		}
		Map<String, Integer> columns = new HashMap<>();
		for (int i = 0; i < header.size(); i++) {
			columns.putIfAbsent(header.get(i).toLowerCase(Locale.ROOT), i);
		}

		Collector collector = new Collector();
		String line;
		int lineNumber = 1;
		while ((line = reader.readLine()) != null) {
			lineNumber++;
			if (line.isBlank()) {
				continue;
			}
			collector.dataRows++;
			List<String> fields = CsvLines.split(line, delimiter());
			if (fields == null || fields.size() < header.size()) {
				collector.reject(lineNumber, RejectionReason.MALFORMED_ROW, "unbalanced quotes or missing fields");
				continue;
			}
			parseRow(fields, columns, lineNumber, collector);
		}
		return collector.finish();
	}

	private void parseRow(List<String> fields, Map<String, Integer> columns, int line, Collector out) {
		String cupsText = fields.get(columns.get("cups"));
		if (!Cups.isValid(cupsText)) {
			out.reject(line, RejectionReason.INVALID_MPRN, "invalid Spanish CUPS or Mod-529 check letters");
			return;
		}
		ReadingQuality quality = parseQuality(fields.get(columns.get("metodo_obtencion")));
		if (quality == null) {
			out.reject(line, RejectionReason.INVALID_QUALITY, "expected Real or Estimada");
			return;
		}
		BigDecimal kwh = parseKwh(fields.get(columns.get("consumo_kwh")), line, out);
		if (kwh == null) {
			return;
		}
		if (kwh.compareTo(maxKwhPerHour) > 0) {
			out.reject(line, RejectionReason.VALUE_ABOVE_SANITY_CAP, "above " + maxKwhPerHour + " kWh per hour");
			return;
		}
		LocalDate date;
		try {
			date = LocalDate.parse(fields.get(columns.get("fecha")), FECHA_FORMAT);
		}
		catch (DateTimeParseException e) {
			out.reject(line, RejectionReason.INVALID_TIMESTAMP, "expected Fecha as yyyy/MM/dd");
			return;
		}
		Matcher hora = HORA_PATTERN.matcher(fields.get(columns.get("hora")));
		if (!hora.matches()) {
			out.reject(line, RejectionReason.INVALID_TIMESTAMP, "expected Hora as HH:mm (01:00..24:00)");
			return;
		}
		int hour = Integer.parseInt(hora.group(1));
		int minute = Integer.parseInt(hora.group(2));
		String offsetText = hora.group(3);
		if (hour < 1 || hour > 24 || minute > 59 || (hour == 24 && minute != 0)) {
			out.reject(line, RejectionReason.INVALID_TIMESTAMP, "Hora out of 01:00..24:00 range");
			return;
		}
		if (minute != 0) {
			out.reject(line, RejectionReason.MISALIGNED_INTERVAL, "hourly Datadis interval end must be on the hour");
			return;
		}

		LocalDateTime endWall = hour == 24 ? date.plusDays(1).atStartOfDay() : date.atTime(hour, 0);
		Cups cups = new Cups(cupsText);
		Candidate candidate = new Candidate(kwh, quality, line);

		if (offsetText != null) {
			ZoneOffset offset;
			try {
				offset = ZoneOffset.of(offsetText);
			}
			catch (RuntimeException e) {
				out.reject(line, RejectionReason.INVALID_TIMESTAMP, "invalid UTC offset on Hora");
				return;
			}
			Instant start = endWall.toInstant(offset).minus(INTERVAL);
			out.resolved.add(new ResolvedRow(cups, start, candidate));
		}
		else {
			out.wallRows.computeIfAbsent(new WallTimeKey(cups, endWall), k -> new ArrayList<>()).add(candidate);
		}
	}

	private static ReadingQuality parseQuality(String raw) {
		if ("real".equalsIgnoreCase(raw)) {
			return ReadingQuality.ACTUAL;
		}
		if ("estimada".equalsIgnoreCase(raw)) {
			return ReadingQuality.ESTIMATED;
		}
		return null;
	}

	private static BigDecimal parseKwh(String text, int line, Collector out) {
		if (text == null || !DECIMAL_PATTERN.matcher(text).matches()) {
			out.reject(line, RejectionReason.INVALID_VALUE, "not a valid decimal number");
			return null;
		}
		BigDecimal value = new BigDecimal(text.replace(',', '.'));
		if (value.signum() < 0) {
			out.reject(line, RejectionReason.NEGATIVE_VALUE, "negative value");
			return null;
		}
		return value;
	}

	private record WallTimeKey(Cups cups, LocalDateTime end) {
	}

	private record Candidate(BigDecimal kwh, ReadingQuality quality, int line) {
	}

	private record ResolvedRow(Cups cups, Instant start, Candidate candidate) {
	}

	private record IntervalKey(String cups, Instant start) {
	}

	private record MeterDay(String cups, LocalDate day) {
	}

	private static final class Collector {

		final Map<WallTimeKey, List<Candidate>> wallRows = new LinkedHashMap<>();

		final List<ResolvedRow> resolved = new ArrayList<>();

		final List<Rejection> rejections = new ArrayList<>();

		int dataRows;

		void reject(int line, RejectionReason reason, String detail) {
			rejections.add(new Rejection(line, reason, detail));
		}

		EuParseResult finish() {
			int exemptAmbiguous = resolveMadridWallTimes();
			int duplicateIdentical = 0;

			Map<IntervalKey, List<Candidate>> byInterval = new LinkedHashMap<>();
			for (ResolvedRow row : resolved) {
				byInterval.computeIfAbsent(new IntervalKey(row.cups().value(), row.start()), k -> new ArrayList<>())
					.add(row.candidate());
			}
			List<EuMeterReading> readings = new ArrayList<>();
			for (Map.Entry<IntervalKey, List<Candidate>> entry : byInterval.entrySet()) {
				List<Candidate> copies = entry.getValue();
				Candidate first = copies.getFirst();
				boolean allIdentical = copies.stream()
					.allMatch(c -> c.kwh().compareTo(first.kwh()) == 0 && c.quality() == first.quality());
				if (!allIdentical) {
					copies.forEach(c -> reject(c.line(), RejectionReason.CONFLICTING_DUPLICATE,
							"interval appears with different values"));
					continue;
				}
				duplicateIdentical += copies.size() - 1;
				Candidate earliestLine = copies.stream().min(Comparator.comparingInt(Candidate::line)).orElseThrow();
				readings.add(new EuMeterReading(entry.getKey().cups(), "ES", entry.getKey().start(), INTERVAL,
						earliestLine.kwh(), earliestLine.quality(), earliestLine.line()));
			}
			readings.sort(Comparator.comparing(EuMeterReading::meterPointId)
				.thenComparing(EuMeterReading::intervalStart));
			rejections.sort(Comparator.comparingInt(Rejection::line));
			return new EuParseResult(FORMAT_CODE, MADRID_ZONE, readings, rejections, dataRows, 0, duplicateIdentical,
					exemptAmbiguous);
		}

		private int resolveMadridWallTimes() {
			Map<MeterDay, Integer> ambiguousPerMeterDay = new HashMap<>();
			int exempt = 0;
			for (Map.Entry<WallTimeKey, List<Candidate>> entry : wallRows.entrySet()) {
				WallTimeKey key = entry.getKey();
				List<ZoneOffset> offsets = MADRID_RULES.getValidOffsets(key.end());
				if (offsets.size() == 1) {
					Instant start = key.end().toInstant(offsets.getFirst()).minus(INTERVAL);
					entry.getValue().forEach(c -> resolved.add(new ResolvedRow(key.cups(), start, c)));
				}
				else if (offsets.isEmpty()) {
					entry.getValue()
						.forEach(c -> reject(c.line(), RejectionReason.NONEXISTENT_LOCAL_TIME,
								"wall time inside Europe/Madrid spring clock-change gap"));
				}
				else {
					MeterDay meterDay = new MeterDay(key.cups().value(), key.end().toLocalDate());
					for (Candidate c : entry.getValue()) {
						reject(c.line(), RejectionReason.AMBIGUOUS_LOCAL_TIME,
								"repeated Europe/Madrid autumn hour without explicit offset");
						int seen = ambiguousPerMeterDay.merge(meterDay, 1, Integer::sum);
						if (seen <= MAX_EXEMPT_AMBIGUOUS_PER_METER_DAY) {
							exempt++;
						}
					}
				}
			}
			return exempt;
		}
	}
}
