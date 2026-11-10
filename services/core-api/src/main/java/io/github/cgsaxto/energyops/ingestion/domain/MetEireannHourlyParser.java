package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parses Met Éireann's hourly station CSV ({@code hlyNNNN.csv}). The file starts with a free-text
 * preamble (station name, column legend); the data header is the first line starting with {@code date,}.
 * Column positions differ between stations (Athenry has fewer columns), so {@code temp} is located by name.
 * Timestamps are UTC, e.g. {@code 31-oct-2026 22:00}, so there is no DST ambiguity (ADR-0018).
 */
public final class MetEireannHourlyParser {

	private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder()
		.parseCaseInsensitive()
		.appendPattern("dd-MMM-uuuu HH:mm")
		.toFormatter(Locale.ENGLISH);

	private MetEireannHourlyParser() {
	}

	public record Observation(Instant observedAt, BigDecimal airTempC) {
	}

	/** @param skippedRows rows in range with a blank or unparsable temperature or timestamp */
	public record Result(List<Observation> observations, int skippedRows) {
	}

	/** Observations at or after {@code since}; rows before it are skipped cheaply (the file holds 30 years). */
	public static Result parse(Reader source, Instant since) throws IOException {
		BufferedReader reader = new BufferedReader(source);
		String line;
		int dateIndex = -1;
		int tempIndex = -1;
		while ((line = reader.readLine()) != null) {
			if (line.startsWith("date,")) {
				List<String> header = List.of(line.split(",", -1));
				dateIndex = header.indexOf("date");
				tempIndex = header.stream().map(String::trim).toList().indexOf("temp");
				break;
			}
		}
		if (tempIndex < 0) {
			throw new UnsupportedMeterFileException("Met Éireann file has no 'date,…temp' header row");
		}
		List<Observation> observations = new ArrayList<>();
		int skipped = 0;
		while ((line = reader.readLine()) != null) {
			if (line.isBlank()) {
				continue;
			}
			String[] fields = line.split(",", -1);
			if (fields.length <= tempIndex) {
				skipped++;
				continue;
			}
			Instant observedAt;
			try {
				observedAt = LocalDateTime.parse(fields[dateIndex].trim(), TIMESTAMP).toInstant(ZoneOffset.UTC);
			}
			catch (DateTimeParseException e) {
				skipped++;
				continue;
			}
			if (observedAt.isBefore(since)) {
				continue;
			}
			String temp = fields[tempIndex].trim();
			if (temp.isEmpty()) {
				skipped++;
				continue;
			}
			try {
				observations.add(new Observation(observedAt, new BigDecimal(temp)));
			}
			catch (NumberFormatException e) {
				skipped++;
			}
		}
		return new Result(List.copyOf(observations), skipped);
	}
}
