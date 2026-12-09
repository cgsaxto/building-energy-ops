package io.github.cgsaxto.energyops.ingestion.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Registry of pluggable {@link EuMeterCsvParser} adapters that auto-detects the market CSV format from its
 * header row and dispatches to the matching national parser (ADR-0027).
 */
public final class EuMeterParserRegistry {

	private final List<EuMeterCsvParser> parsers;

	public EuMeterParserRegistry(List<EuMeterCsvParser> parsers) {
		this.parsers = List.copyOf(Objects.requireNonNull(parsers));
		if (this.parsers.isEmpty()) {
			throw new IllegalArgumentException("At least one EuMeterCsvParser must be registered");
		}
	}

	/** Default EU registry: Ireland (ESB Networks HDF / GENERIC) alongside Spain (Datadis CUPS CSV). */
	public static EuMeterParserRegistry withDefaults() {
		return new EuMeterParserRegistry(List.of(new EsbHdfAdapterParser(), new DatadisCupsCsvParser()));
	}

	public List<EuMeterCsvParser> parsers() {
		return parsers;
	}

	public EuParseResult parse(Reader source) throws IOException {
		String content = readAll(source);
		BufferedReader peek = new BufferedReader(new StringReader(content));
		String headerLine = peek.readLine();
		if (headerLine == null) {
			throw new UnsupportedMeterFileException("File is empty");
		}
		for (EuMeterCsvParser parser : parsers) {
			List<String> columns = CsvLines.split(headerLine, parser.delimiter());
			if (columns != null && parser.supportsHeader(columns)) {
				return parser.parse(new StringReader(content));
			}
		}
		String supported = parsers.stream().map(EuMeterCsvParser::formatCode).collect(Collectors.joining(", "));
		throw new UnsupportedMeterFileException("Unrecognised meter file header; supported formats: " + supported);
	}

	private static String readAll(Reader reader) throws IOException {
		StringBuilder sb = new StringBuilder();
		char[] buf = new char[4096];
		int n;
		while ((n = reader.read(buf)) != -1) {
			sb.append(buf, 0, n);
		}
		return sb.toString();
	}
}
