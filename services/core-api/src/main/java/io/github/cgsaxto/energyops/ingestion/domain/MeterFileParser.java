package io.github.cgsaxto.energyops.ingestion.domain;

import io.github.cgsaxto.energyops.buildings.Mprn;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.shared.time.LocalTimeResolution;

/**
 * Parses meter files (HDF and generic CSV) into normalised readings, without touching the database.
 *
 * <p>Time handling follows ADR-0019: rows are kept until ambiguity is checked; the interval
 * <em>end</em> is resolved to a unique instant first and 30 elapsed minutes are subtracted afterwards;
 * ambiguous autumn wall times are rejected; the reading's day is the local date of its start.
 *
 * <p>The result is independent of row order: readings are returned sorted by meter and interval start.
 */
public final class MeterFileParser {

	public static final Duration INTERVAL = Duration.ofMinutes(30);

	/** Sanity cap per 30-minute interval (1 MWh = 2 MW average): far above any office, catches unit errors. */
	public static final BigDecimal DEFAULT_MAX_KWH_PER_INTERVAL = new BigDecimal("1000");

	/** At most two wall times x two rows per meter and autumn change day are exempt from the threshold. */
	static final int MAX_EXEMPT_AMBIGUOUS_PER_METER_DAY = 4;

	private static final DateTimeFormatter HDF_TIMESTAMP = DateTimeFormatter.ofPattern("dd-MM-uuuu HH:mm")
		.withResolverStyle(ResolverStyle.STRICT);

	private static final Pattern HDF_READ_TYPE = Pattern.compile("Active (Import|Export) Interval \\((kW|kWh)\\)");

	private static final BigDecimal HALF_HOUR_IN_HOURS = new BigDecimal("0.5");

	private final BigDecimal maxKwhPerInterval;

	public MeterFileParser() {
		this(DEFAULT_MAX_KWH_PER_INTERVAL);
	}

	public MeterFileParser(BigDecimal maxKwhPerInterval) {
		this.maxKwhPerInterval = Objects.requireNonNull(maxKwhPerInterval);
	}

	/**
	 * @throws UnsupportedMeterFileException if the header matches no known format
	 */
	public ParseResult parse(Reader source) throws IOException {
		BufferedReader reader = new BufferedReader(source);
		String headerLine = reader.readLine();
		if (headerLine == null) {
			throw new UnsupportedMeterFileException("File is empty");
		}
		List<String> header = CsvLines.split(headerLine);
		MeterFileFormat format = header == null ? null : MeterFileFormat.detect(header).orElse(null);
		if (format == null) {
			throw new UnsupportedMeterFileException("Unrecognised header; expected columns of "
					+ MeterFileFormat.HDF.requiredColumns() + " or " + MeterFileFormat.GENERIC.requiredColumns());
		}
		Map<String, Integer> columns = new HashMap<>();
		for (int i = 0; i < header.size(); i++) {
			columns.putIfAbsent(header.get(i), i);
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
			List<String> fields = CsvLines.split(line);
			if (fields == null || fields.size() < header.size()) {
				collector.reject(lineNumber, RejectionReason.MALFORMED_ROW, "unbalanced quotes or missing fields");
				continue;
			}
			if (format == MeterFileFormat.HDF) {
				parseHdfRow(fields, columns, lineNumber, collector);
			}
			else {
				parseGenericRow(fields, columns, lineNumber, collector);
			}
		}
		return collector.finish(format);
	}

	// --- HDF -----------------------------------------------------------------------------------------

	private void parseHdfRow(List<String> fields, Map<String, Integer> columns, int line, Collector out) {
		Matcher readType = HDF_READ_TYPE.matcher(fields.get(columns.get("Read Type")));
		if (!readType.matches()) {
			out.reject(line, RejectionReason.UNSUPPORTED_READ_TYPE, "unsupported read type");
			return;
		}
		if (readType.group(1).equals("Export")) {
			out.ignoredExport++;
			return;
		}
		String mprnText = fields.get(columns.get("MPRN"));
		if (!Mprn.isValid(mprnText)) {
			out.reject(line, RejectionReason.INVALID_MPRN, "MPRN must be 11 digits");
			return;
		}
		BigDecimal kwh = parseKwh(fields.get(columns.get("Read Value")), line, out);
		if (kwh == null) {
			return;
		}
		if (readType.group(2).equals("kW")) {
			kwh = kwh.multiply(HALF_HOUR_IN_HOURS);
		}
		if (kwh.compareTo(maxKwhPerInterval) > 0) {
			out.reject(line, RejectionReason.VALUE_ABOVE_SANITY_CAP, "above " + maxKwhPerInterval + " kWh per interval");
			return;
		}
		LocalDateTime end;
		try {
			end = LocalDateTime.parse(fields.get(columns.get("Read Date and End Time")), HDF_TIMESTAMP);
		}
		catch (DateTimeParseException e) {
			out.reject(line, RejectionReason.INVALID_TIMESTAMP, "expected dd-MM-yyyy HH:mm");
			return;
		}
		if (end.getMinute() % 30 != 0 || end.getSecond() != 0) {
			out.reject(line, RejectionReason.MISALIGNED_INTERVAL, "end time not on a half hour");
			return;
		}
		// Keep the row with its wall time; ambiguity is decided per (MPRN, wall time) once all rows are read.
		out.hdfRows.computeIfAbsent(new WallTimeKey(new Mprn(mprnText), end), k -> new ArrayList<>())
			.add(new Candidate(kwh, ReadingQuality.ACTUAL, line));
	}

	// --- Generic CSV ---------------------------------------------------------------------------------

	private void parseGenericRow(List<String> fields, Map<String, Integer> columns, int line, Collector out) {
		String mprnText = fields.get(columns.get("mprn"));
		if (!Mprn.isValid(mprnText)) {
			out.reject(line, RejectionReason.INVALID_MPRN, "MPRN must be 11 digits");
			return;
		}
		Instant start;
		try {
			// An explicit offset is mandatory: no wall-time guessing in our own format.
			start = OffsetDateTime.parse(fields.get(columns.get("interval_start"))).toInstant();
		}
		catch (DateTimeParseException e) {
			out.reject(line, RejectionReason.INVALID_TIMESTAMP, "expected ISO-8601 with offset, e.g. 2026-10-25T01:00+01:00");
			return;
		}
		if (start.getEpochSecond() % INTERVAL.toSeconds() != 0) {
			out.reject(line, RejectionReason.MISALIGNED_INTERVAL, "interval start not on a half hour");
			return;
		}
		ReadingQuality quality;
		try {
			quality = ReadingQuality.valueOf(fields.get(columns.get("quality")));
		}
		catch (IllegalArgumentException e) {
			out.reject(line, RejectionReason.INVALID_QUALITY, "expected ACTUAL or ESTIMATED");
			return;
		}
		BigDecimal kwh = parseKwh(fields.get(columns.get("kwh")), line, out);
		if (kwh == null) {
			return;
		}
		if (kwh.compareTo(maxKwhPerInterval) > 0) {
			out.reject(line, RejectionReason.VALUE_ABOVE_SANITY_CAP, "above " + maxKwhPerInterval + " kWh per interval");
			return;
		}
		out.resolved.add(new ResolvedRow(new Mprn(mprnText), start, new Candidate(kwh, quality, line)));
	}

	private static BigDecimal parseKwh(String text, int line, Collector out) {
		BigDecimal value;
		try {
			value = new BigDecimal(text);
		}
		catch (NumberFormatException e) {
			out.reject(line, RejectionReason.INVALID_VALUE, "not a number");
			return null;
		}
		if (value.signum() < 0) {
			out.reject(line, RejectionReason.NEGATIVE_VALUE, "negative value");
			return null;
		}
		return value;
	}

	// --- Collection and resolution --------------------------------------------------------------------

	private record WallTimeKey(Mprn mprn, LocalDateTime end) {
	}

	private record Candidate(BigDecimal kwh, ReadingQuality quality, int line) {
	}

	private record ResolvedRow(Mprn mprn, Instant start, Candidate candidate) {
	}

	private record IntervalKey(Mprn mprn, Instant start) {
	}

	private record MeterDay(Mprn mprn, LocalDate day) {
	}

	private static final class Collector {

		final Map<WallTimeKey, List<Candidate>> hdfRows = new LinkedHashMap<>();

		final List<ResolvedRow> resolved = new ArrayList<>();

		final List<Rejection> rejections = new ArrayList<>();

		int dataRows;

		int ignoredExport;

		void reject(int line, RejectionReason reason, String detail) {
			rejections.add(new Rejection(line, reason, detail));
		}

		ParseResult finish(MeterFileFormat format) {
			int exemptAmbiguous = resolveHdfWallTimes();
			int duplicateIdentical = 0;

			Map<IntervalKey, List<Candidate>> byInterval = new LinkedHashMap<>();
			for (ResolvedRow row : resolved) {
				byInterval.computeIfAbsent(new IntervalKey(row.mprn(), row.start()), k -> new ArrayList<>())
					.add(row.candidate());
			}
			List<ParsedReading> readings = new ArrayList<>();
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
				readings.add(new ParsedReading(entry.getKey().mprn(), entry.getKey().start(), INTERVAL,
						earliestLine.kwh(), earliestLine.quality(), earliestLine.line()));
			}
			readings.sort(Comparator.comparing((ParsedReading r) -> r.mprn().value())
				.thenComparing(ParsedReading::intervalStart));
			rejections.sort(Comparator.comparingInt(Rejection::line));
			return new ParseResult(format, readings, rejections, dataRows, ignoredExport, duplicateIdentical,
					exemptAmbiguous);
		}

		/** Resolves every HDF end wall time; returns how many ambiguity rejections are threshold-exempt. */
		private int resolveHdfWallTimes() {
			Map<MeterDay, Integer> ambiguousPerMeterDay = new HashMap<>();
			int exempt = 0;
			for (Map.Entry<WallTimeKey, List<Candidate>> entry : hdfRows.entrySet()) {
				WallTimeKey key = entry.getKey();
				switch (DublinTime.resolve(key.end())) {
					case LocalTimeResolution.Unique(Instant end) -> {
						Instant start = end.minus(INTERVAL); // elapsed time, after resolving the instant
						entry.getValue().forEach(c -> resolved.add(new ResolvedRow(key.mprn(), start, c)));
					}
					case LocalTimeResolution.Ambiguous ambiguous -> {
						MeterDay meterDay = new MeterDay(key.mprn(), key.end().toLocalDate());
						for (Candidate c : entry.getValue()) {
							reject(c.line(), RejectionReason.AMBIGUOUS_LOCAL_TIME,
									"repeated autumn hour without offset");
							int seen = ambiguousPerMeterDay.merge(meterDay, 1, Integer::sum);
							if (seen <= MAX_EXEMPT_AMBIGUOUS_PER_METER_DAY) {
								exempt++;
							}
						}
					}
					case LocalTimeResolution.Nonexistent nonexistent -> entry.getValue()
						.forEach(c -> reject(c.line(), RejectionReason.NONEXISTENT_LOCAL_TIME,
								"wall time inside the spring clock-change gap"));
				}
			}
			return exempt;
		}
	}
}
